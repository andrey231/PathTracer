package dev.pathtracer.mc;

import com.mojang.blaze3d.platform.NativeImage;
import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Img;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import static org.lwjgl.vulkan.VK13.*;

public final class LabPbrAtlas implements AutoCloseable {

	private static final int NEUTRAL_N = 0xFF_FF_80_80;

	private static final int NEUTRAL_S = 0xFF_00_0A_00;
	private static final CompletableFuture<Void> READY = CompletableFuture.completedFuture(null);

	private record SpriteRect(Identifier name, int x, int y, int w, int h) {}

	private final VkCtx ctx;
	private final FrameRing ring;
	private Img normal, specular;
	private List<SpriteRect> pendingSprites;
	private int pendingW, pendingH;
	private record Channel(int[] pixels, int count) {}
	private record Prepared(int width, int height, Channel normal, Channel specular) {}
	private CompletableFuture<Prepared> preparation;

	public LabPbrAtlas(VkCtx ctx, FrameRing ring) {
		this.ctx = ctx;
		this.ring = ring;
	}

	public void schedule(int width, int height, Iterable<TextureAtlasSprite> sprites) {
		List<SpriteRect> list = new ArrayList<>();
		for (TextureAtlasSprite s : sprites) {
			list.add(new SpriteRect(s.contents().name(), s.getX(), s.getY(), s.contents().width(), s.contents().height()));
		}
		pendingSprites = list;
		preparation = null;

		ring.retire(normal);
		ring.retire(specular);
		normal = specular = null;
		pendingW = width;
		pendingH = height;
	}

	public long normalView() {
		return normal == null ? 0 : normal.view;
	}

	public long specularView() {
		return specular == null ? 0 : specular.view;
	}

	CompletableFuture<?> prepare(Executor worker, ResourceManager resources) {
		if (pendingSprites == null) return preparation == null ? READY : preparation;
		List<SpriteRect> sprites = pendingSprites;
		int w = pendingW, h = pendingH;
		pendingSprites = null;
		preparation = CompletableFuture.supplyAsync(() -> {
			Channel normals = readChannel(resources, sprites, w, h, "_n", NEUTRAL_N);
			Channel speculars = readChannel(resources, sprites, w, h, "_s", NEUTRAL_S);
			return new Prepared(w, h, normals, speculars);
		}, worker);
		return preparation;
	}

	void collectSpriteTextures(java.util.Set<Identifier> textures) {
		if (pendingSprites == null) return;
		for (SpriteRect sprite : pendingSprites) {
			textures.add(Identifier.fromNamespaceAndPath(sprite.name.getNamespace(),
					"textures/" + sprite.name.getPath() + ".png"));
		}
	}

	public void update(VkCommandBuffer cb) {
		if (preparation == null || !preparation.isDone()) return;
		CompletableFuture<Prepared> finished = preparation;
		preparation = null;
		try {
			Prepared prepared = finished.join();
			normal = uploadChannel(cb, prepared.width, prepared.height, prepared.normal);
			specular = uploadChannel(cb, prepared.width, prepared.height, prepared.specular);
			if (prepared.normal.count != 0 || prepared.specular.count != 0) {
				PathTracerClient.LOGGER.info("[pathtracer] LabPBR atlas {}x{} uploaded: {} with _n, {} with _s",
						prepared.width, prepared.height, prepared.normal.count, prepared.specular.count);
			}
		} catch (CompletionException e) {
			PathTracerClient.LOGGER.warn("LabPBR atlas preparation failed", e.getCause());
		}
	}

	private static Channel readChannel(ResourceManager resources, List<SpriteRect> sprites, int w, int h, String suffix, int neutral) {
		int[] pixels = null;
		int count = 0;
		for (SpriteRect sprite : sprites) {
			if (Thread.currentThread().isInterrupted()) break;
			Identifier id = Identifier.fromNamespaceAndPath(sprite.name.getNamespace(),
					"textures/" + sprite.name.getPath() + suffix + ".png");
			Optional<Resource> resource = resources.getResource(id);
			if (resource.isEmpty()) continue;
			if (pixels == null) {
				pixels = new int[Math.multiplyExact(w, h)];
				Arrays.fill(pixels, neutral);
			}
			if (blit(pixels, w, h, sprite, id, resource.get())) count++;
		}
		return new Channel(count == 0 ? null : pixels, count);
	}

	private Img uploadChannel(VkCommandBuffer cb, int w, int h, Channel channel) {
		if (channel.pixels == null) return null;
		int usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
		Buf staging = Buf.staging(ctx, (long) channel.pixels.length * Integer.BYTES);
		ring.retire(staging);
		MemoryUtil.memIntBuffer(staging.mapped, channel.pixels.length).put(channel.pixels);
		Img image = new Img(ctx, w, h, VK_FORMAT_R8G8B8A8_UNORM, usage);
		image.toGeneral(cb);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
			region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.imageExtent().set(w, h, 1);
			vkCmdCopyBufferToImage(cb, staging.handle, image.image, VK_IMAGE_LAYOUT_GENERAL, region);
		}
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT);
		return image;
	}

	private static boolean blit(int[] dst, int atlasW, int atlasH, SpriteRect s, Identifier id, Resource resource) {
		try (InputStream in = resource.open(); NativeImage img = NativeImage.read(in)) {
			int[] px = img.getPixelsABGR();
			int iw = img.getWidth();

			int ih = Math.min(img.getHeight(), iw * s.h / Math.max(s.w, 1));
			for (int y = 0; y < s.h; y++) {
				int ty = s.y + y;
				if (ty >= atlasH) break;
				int sy = y * ih / s.h;
				for (int x = 0; x < s.w; x++) {
					int tx = s.x + x;
					if (tx >= atlasW) break;
					int sx = x * iw / s.w;
					dst[ty * atlasW + tx] = px[sy * iw + sx];
				}
			}
			return true;
		} catch (Exception e) {
			PathTracerClient.LOGGER.warn("[pathtracer] failed to load {}: {}", id, e.toString());
			return false;
		}
	}

	@Override
	public void close() {
		if (normal != null) normal.close();
		if (specular != null) specular.close();
	}
}
