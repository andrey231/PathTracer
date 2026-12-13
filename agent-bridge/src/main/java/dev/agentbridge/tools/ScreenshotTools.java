package dev.agentbridge.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import dev.agentbridge.AgentBridge;
import dev.agentbridge.FrameScheduler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import javax.imageio.ImageIO;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.CompletableFuture;

public final class ScreenshotTools {
	private ScreenshotTools() {}

	private record Frame(int width, int height, int[] argb) {}

	public static void register() {
		ToolRegistry.register("screenshot",
				"Capture the frame the game rendered (read back from the GPU, no window focus needed). Saved as PNG under "
						+ "<game>/agent-bridge/screenshots and returned as an image. hud=false hides the HUD for the capture. "
						+ "max_width downsizes (default 1280; 0 = full size) to save tokens; crop=[x,y,w,h] in full-size pixels.",
				Schema.obj()
						.prop("hud", "boolean", "Include HUD/hand (default true)")
						.prop("max_width", "integer", "Downscale to at most this width (default 1280, 0 = no limit)")
						.arrayProp("crop", "integer", "Optional [x, y, width, height] in full-resolution pixels")
						.prop("name", "string", "File name without extension (default timestamp)")
						.build(),
				30_000,
				args -> {
					boolean hud = args.bool("hud", true);
					boolean[] toggled = {false};
					CompletableFuture<Frame> frame = FrameScheduler.call(() -> {
						Minecraft mc = Minecraft.getInstance();
						if (!hud && !mc.gui.hud.isHidden() && mc.level != null) {
							mc.gui.hud.toggle();
							toggled[0] = true;
						}
						return null;
					}).thenCompose(v -> toggled[0] ? FrameScheduler.waitFrames(2) : CompletableFuture.completedFuture(null))
							.thenCompose(v -> FrameScheduler.compose(ScreenshotTools::capture))
							.whenComplete((f, t) -> {
								if (toggled[0]) FrameScheduler.call(() -> {
									Minecraft.getInstance().gui.hud.toggle();
									return null;
								});
							});
					return frame.thenApplyAsync(f -> encode(f, args));
				});
	}

	static CompletableFuture<JsonObject> capturePathFrame(String name, int maxWidth) {
		JsonObject options = new JsonObject();
		options.addProperty("name", name);
		options.addProperty("max_width", maxWidth);
		return capture().thenApplyAsync(frame -> encode(frame, new Args(options)).data());
	}

	private static CompletableFuture<Frame> capture() {
		CompletableFuture<Frame> out = new CompletableFuture<>();
		Minecraft mc = Minecraft.getInstance();
		Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), img -> {
			try (NativeImage image = img) {
				out.complete(new Frame(image.getWidth(), image.getHeight(), image.getPixels()));
			} catch (Throwable t) {
				out.completeExceptionally(t);
			}
		});
		return out;
	}

	private static ToolResult encode(Frame f, Args args) {
		try {
			BufferedImage img = new BufferedImage(f.width, f.height, BufferedImage.TYPE_INT_RGB);
			img.setRGB(0, 0, f.width, f.height, f.argb, 0, f.width);

			JsonArray crop = args.has("crop") ? args.raw("crop").getAsJsonArray() : null;
			if (crop != null) {
				if (crop.size() != 4) throw new Args.BadArgument("crop must be [x, y, width, height]");
				int cx = clamp(crop.get(0).getAsInt(), 0, f.width - 1), cy = clamp(crop.get(1).getAsInt(), 0, f.height - 1);
				int cw = clamp(crop.get(2).getAsInt(), 1, f.width - cx), ch = clamp(crop.get(3).getAsInt(), 1, f.height - cy);
				img = img.getSubimage(cx, cy, cw, ch);
			}
			int maxWidth = args.integer("max_width", 1280);
			if (maxWidth > 0 && img.getWidth() > maxWidth) {
				int h = Math.max(1, img.getHeight() * maxWidth / img.getWidth());
				BufferedImage scaled = new BufferedImage(maxWidth, h, BufferedImage.TYPE_INT_RGB);
				var g = scaled.createGraphics();
				g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
				g.drawImage(img, 0, 0, maxWidth, h, null);
				g.dispose();
				img = scaled;
			}

			ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			ImageIO.write(img, "png", bytes);
			byte[] png = bytes.toByteArray();

			String name = args.str("name", new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date()));
			name = name.replaceAll("[^A-Za-z0-9_.-]", "_");
			Path dir = AgentBridge.dataDir().resolve("screenshots");
			Files.createDirectories(dir);
			Path file = dir.resolve(name + ".png");
			Files.write(file, png);

			JsonObject o = new JsonObject();
			o.addProperty("path", file.toAbsolutePath().toString());
			o.addProperty("frame_width", f.width);
			o.addProperty("frame_height", f.height);
			o.addProperty("width", img.getWidth());
			o.addProperty("height", img.getHeight());
			o.addProperty("bytes", png.length);
			return new ToolResult(o, png);
		} catch (Args.BadArgument e) {
			throw e;
		} catch (Exception e) {
			throw new RuntimeException("screenshot encoding failed: " + e.getMessage(), e);
		}
	}

	private static int clamp(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}
}
