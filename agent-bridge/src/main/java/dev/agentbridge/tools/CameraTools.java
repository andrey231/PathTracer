package dev.agentbridge.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agentbridge.FrameScheduler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;

import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

public final class CameraTools {
	private CameraTools() {}

	private static boolean pathRunning;

	public static void register() {
		ToolRegistry.register("set_camera",
				"Teleport the player (camera) and/or set its rotation in one call, then wait until it took effect. "
						+ "Position needs cheats (uses /tp). Yaw: 0 = south (+Z), 90 = west, 180 = north, -90 = east. "
						+ "Pitch: -90 up, 0 horizon, 90 down. fly=true keeps the player in the air (creative/spectator).",
				Schema.obj()
						.prop("x", "number", "Feet position X (optional)")
						.prop("y", "number", "Feet position Y (optional)")
						.prop("z", "number", "Feet position Z (optional)")
						.prop("yaw", "number", "Yaw in degrees (optional)")
						.prop("pitch", "number", "Pitch in degrees (optional)")
						.prop("fly", "boolean", "Enable/disable flying (optional)")
						.build(),
				30_000,
				args -> {
					boolean hasPos = args.has("x") || args.has("y") || args.has("z");
					if (hasPos && !(args.has("x") && args.has("y") && args.has("z")))
						throw new Args.BadArgument("x, y and z must be given together");
					CompletableFuture<double[]> target = FrameScheduler.call(() -> {
						LocalPlayer p = requirePlayer();
						double x = args.num("x", p.getX()), y = args.num("y", p.getY()), z = args.num("z", p.getZ());
						float yaw = (float) args.num("yaw", p.getYRot()), pitch = clampPitch((float) args.num("pitch", p.getXRot()));
						if (args.has("fly")) setFlying(p, args.bool("fly", false));
						if (hasPos) {
							Minecraft.getInstance().getConnection().sendCommand(String.format(Locale.ROOT,
									"tp @s %.4f %.4f %.4f %.3f %.3f", x, y, z, yaw, pitch));
						}
						setRotation(p, yaw, pitch);
						return new double[]{x, y, z, yaw, pitch};
					});
					return target.thenCompose(t -> FrameScheduler.waitUntil(() -> {
						LocalPlayer p = requirePlayer();
						return !hasPos || p.position().distanceToSqr(t[0], t[1], t[2]) < 1e-4;
					}, 10_000, "player at target position (are cheats enabled?)")
							.thenCompose(v -> FrameScheduler.call(() -> {
								setRotation(requirePlayer(), (float) t[3], (float) t[4]);
								return null;
							}))
							.thenCompose(v -> FrameScheduler.waitFrames(2))
							.thenCompose(v -> FrameScheduler.call(() -> ToolResult.of(StateTools.player()))));
				});

		ToolRegistry.register("camera_path",
				"Move a flying camera on a linear path, one step per rendered frame. Capture PNGs during the movement.",
				Schema.obj().prop("dx", "number", "Horizontal X displacement")
						.prop("dy", "number", "Vertical displacement")
						.prop("dz", "number", "Horizontal Z displacement")
						.prop("yaw", "number", "Yaw change in degrees")
						.prop("pitch", "number", "Pitch change in degrees")
						.prop("frames", "integer", "Number of motion frames, 2 to 1200")
						.prop("capture_every", "integer", "Capture interval in frames, zero captures endpoints")
						.prop("name", "string", "Screenshot filename prefix")
						.prop("max_width", "integer", "Maximum capture width, default 960")
						.build(), 120_000, args -> FrameScheduler.compose(() -> runPath(args)));

		ToolRegistry.register("look_at",
				"Rotate the camera to look at a world point (block center if integers are given as block coords + 0.5).",
				Schema.obj()
						.prop("x", "number", "Target X").prop("y", "number", "Target Y").prop("z", "number", "Target Z")
						.required("x", "y", "z").build(),
				10_000,
				args -> FrameScheduler.call(() -> {
					LocalPlayer p = requirePlayer();
					double dx = args.requireNum("x") - p.getX(), dy = args.requireNum("y") - p.getEyeY(), dz = args.requireNum("z") - p.getZ();
					float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
					float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
					setRotation(p, yaw, clampPitch(pitch));
					return null;
				}).thenCompose(v -> FrameScheduler.waitFrames(2)).thenCompose(v -> FrameScheduler.call(() -> ToolResult.of(StateTools.player()))));

		ToolRegistry.register("rotate",
				"Rotate the camera relative to the current direction.",
				Schema.obj()
						.prop("yaw", "number", "Degrees to add to yaw (positive = turn right)")
						.prop("pitch", "number", "Degrees to add to pitch (positive = look down)")
						.build(),
				10_000,
				args -> FrameScheduler.call(() -> {
					LocalPlayer p = requirePlayer();
					setRotation(p, p.getYRot() + (float) args.num("yaw", 0), clampPitch(p.getXRot() + (float) args.num("pitch", 0)));
					return null;
				}).thenCompose(v -> FrameScheduler.waitFrames(2)).thenCompose(v -> FrameScheduler.call(() -> ToolResult.of(StateTools.player()))));
	}

	private static CompletableFuture<ToolResult> runPath(Args args) {
		LocalPlayer player = requirePlayer();
		if (!player.getAbilities().flying) throw new IllegalStateException("enable creative or spectator flight before a camera path");
		if (pathRunning) throw new IllegalStateException("a camera path is already running");
		int frames = args.integer("frames", 120), every = args.integer("capture_every", 0);
		int width = args.integer("max_width", 960);
		if (frames < 2 || frames > 1200 || every < 0 || width < 0 || (every > 0 && frames / every > 30))
			throw new Args.BadArgument("frames must be 2 to 1200, capture interval and width nonnegative, at most 32 captures");
		Vec3 start = player.position();
		Vec3 delta = new Vec3(args.num("dx", 0), args.num("dy", 0), args.num("dz", 0));
		float yaw = player.getYRot(), pitch = player.getXRot();
		float dyaw = (float) args.num("yaw", 0), dpitch = (float) args.num("pitch", 0);
		if (!(delta.length() <= 64 && Float.isFinite(dyaw) && Float.isFinite(dpitch)))
			throw new Args.BadArgument("path displacement must be at most 64 blocks and rotation finite");
		String name = args.str("name", "camera-path-" + FrameScheduler.frame());
		var captures = new ArrayList<CompletableFuture<JsonObject>>();
		int[] step = {0};
		pathRunning = true;
		CompletableFuture<Void> motion = FrameScheduler.waitUntil(() -> {
			var client = Minecraft.getInstance();
			if (client.player != player || client.level == null || client.isPaused())
				throw new IllegalStateException("camera path interrupted by world change or pause");
			int current = step[0]++;
			if (current == 0 || current == frames || (every > 0 && current % every == 0))
				captures.add(ScreenshotTools.capturePathFrame(name + "-" + current, width));
			if (current == frames) return true;
			float progress = (current + 1f) / frames;
			player.setDeltaMovement(Vec3.ZERO);
			player.setPos(start.add(delta.scale(progress)));
			setRotation(player, Mth.wrapDegrees(yaw + dyaw * progress), clampPitch(pitch + dpitch * progress));
			player.setOldPosAndRot();
			return false;
		}, 100_000, "camera path");
		return motion.whenComplete((v, error) -> pathRunning = false)
				.thenCompose(v -> CompletableFuture.allOf(captures.toArray(CompletableFuture[]::new)))
				.thenApply(v -> {
					JsonArray images = new JsonArray();
					captures.forEach(capture -> images.add(capture.join()));
					JsonObject result = new JsonObject();
					result.addProperty("frames", frames);
					result.add("captures", images);
					return ToolResult.of(result);
				});
	}

	static LocalPlayer requirePlayer() {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null) throw new IllegalStateException("not in a world");
		return p;
	}

	private static float clampPitch(float pitch) {
		return Math.max(-90f, Math.min(90f, pitch));
	}

	private static void setRotation(LocalPlayer p, float yaw, float pitch) {
		p.setYRot(yaw);
		p.setXRot(pitch);
		p.yRotO = yaw;
		p.xRotO = pitch;
		p.setYHeadRot(yaw);
		p.yHeadRotO = yaw;
		p.yBodyRot = yaw;
		p.yBodyRotO = yaw;
	}

	private static void setFlying(LocalPlayer p, boolean fly) {
		if (fly && !p.getAbilities().mayfly) throw new IllegalStateException("flying is not allowed in this game mode");
		p.getAbilities().flying = fly;
		p.onUpdateAbilities();
	}
}
