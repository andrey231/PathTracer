package dev.pathtracer.mc;

import com.mojang.blaze3d.platform.NativeImage;
import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Img;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static org.lwjgl.vulkan.VK13.*;

public final class PbrLibrary implements AutoCloseable {
	private static final int NEUTRAL_N = 0xFF_FF_80_80;
	private static final int NEUTRAL_S = 0xFF_00_0A_00;

	private record Pair(Img normal, Img specular) {}
	private static final Pair NO_MAPS = new Pair(null, null);
	private record Pixels(int width, int height, int[] rgba) {}
	private record PendingSingle(Identifier base, Pixels pixels, boolean normal) {}
	private CompletableFuture<List<PendingSingle>> singlePreparation;

	private final VkCtx ctx;
	private final FrameRing ring;
	private final java.util.concurrent.ExecutorService atlasWorker = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
		Thread thread = new Thread(task, "pathtracer-pbr-atlases");
		thread.setDaemon(true);
		return thread;
	});
	private final Map<Identifier, LabPbrAtlas> atlases = new HashMap<>();
	private final Map<Identifier, Pair> singles = new HashMap<>();
	private final Map<Img, Buf> uploads = new java.util.LinkedHashMap<>();
	private Img neutralN, neutralS;
	private final long[] result = new long[2];

	public PbrLibrary(VkCtx ctx, FrameRing ring) {
		this.ctx = ctx;
		this.ring = ring;
	}

	public void onAtlasUploaded(Identifier atlas, SpriteLoader.Preparations prep) {
		atlases.computeIfAbsent(atlas, a -> new LabPbrAtlas(ctx, ring)).schedule(prep.width(), prep.height(), prep.regions().values());
	}

	public void invalidateSingles() {
		for (Pair p : singles.values()) {
			if (p != null) {
				retireSingle(p.normal);
				retireSingle(p.specular);
			}
		}
		singles.clear();
	}

	private void retireSingle(Img image) {
		if (image != null) {
			Buf staging = uploads.remove(image);
			if (staging != null) {
				staging.close();
			}

			ring.retire(image);
		}
	}

	public long[] lookup(Identifier location) {
		LabPbrAtlas atlas = location == null ? null : atlases.get(location);
		if (atlas != null) {
			result[0] = atlas.normalView() != 0 ? atlas.normalView() : neutralN();
			result[1] = atlas.specularView() != 0 ? atlas.specularView() : neutralS();
			return result;
		}
		Pair pair = location == null ? null : singles.computeIfAbsent(location, this::loadSingle);
		result[0] = pair != null && pair.normal != null ? pair.normal.view : neutralN();
		result[1] = pair != null && pair.specular != null ? pair.specular.view : neutralS();
		return result;
	}

	private long neutralN() {
		if (neutralN == null) neutralN = solid(NEUTRAL_N);
		return neutralN.view;
	}

	private long neutralS() {
		if (neutralS == null) neutralS = solid(NEUTRAL_S);
		return neutralS.view;
	}

	private Img solid(int rgba) {
		Buf staging = Buf.staging(ctx, 4);
		MemoryUtil.memPutInt(staging.mapped, rgba);
		Img img = new Img(ctx, 1, 1, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
		uploads.put(img, staging);
		return img;
	}

	private Pair loadSingle(Identifier location) {
		String path = location.getPath();
		if (!path.endsWith(".png")) return NO_MAPS;
		String base = path.substring(0, path.length() - 4);
		Img n = loadImage(Identifier.fromNamespaceAndPath(location.getNamespace(), base + "_n.png"));
		Img s = loadImage(Identifier.fromNamespaceAndPath(location.getNamespace(), base + "_s.png"));
		if (n == null && s == null) return NO_MAPS;
		PathTracerClient.LOGGER.info("[pathtracer] LabPBR for {}: _n {}, _s {}", location, n != null, s != null);
		return new Pair(n, s);
	}

	private Img loadImage(Identifier id) {
		Optional<Resource> resource = Minecraft.getInstance().getResourceManager().getResource(id);
		return resource.map(r -> queueImage(readImage(id, r))).orElse(null);
	}

	private static Pixels readImage(Identifier id, Resource resource) {
		try (InputStream in = resource.open(); NativeImage image = NativeImage.read(in)) {
			return new Pixels(image.getWidth(), image.getHeight(), image.getPixelsABGR());
		} catch (Exception e) {
			PathTracerClient.LOGGER.warn("[pathtracer] failed to load {}: {}", id, e.toString());
			return null;
		}
	}

	private Img queueImage(Pixels pixels) {
		if (pixels == null) return null;
		Buf staging = Buf.staging(ctx, (long) pixels.rgba.length * 4);
		MemoryUtil.memIntBuffer(staging.mapped, pixels.rgba.length).put(pixels.rgba);
		Img image = new Img(ctx, pixels.width, pixels.height, VK_FORMAT_R8G8B8A8_UNORM,
				VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
		uploads.put(image, staging);
		return image;
	}

	void prepareAtlases() {
		ResourceManager resources = Minecraft.getInstance().getResourceManager();
		for (LabPbrAtlas atlas : atlases.values()) atlas.prepare(atlasWorker, resources);
	}

	CompletableFuture<Void> prepareReload(ResourceManager resources, Executor executor) {
		var atlasTextures = new HashSet<Identifier>();
		for (LabPbrAtlas atlas : atlases.values()) atlas.collectSpriteTextures(atlasTextures);
		var work = new ArrayList<CompletableFuture<?>>();
		for (LabPbrAtlas atlas : atlases.values()) {
			work.add(atlas.prepare(atlasWorker, resources).exceptionally(failure -> null));
		}
		singlePreparation = CompletableFuture.supplyAsync(() -> {
			List<PendingSingle> prepared = new ArrayList<>();
			for (var e : resources.listResources("textures", id ->
					id.getPath().endsWith("_n.png") || id.getPath().endsWith("_s.png")).entrySet()) {
				String path = e.getKey().getPath();
				Identifier base = Identifier.fromNamespaceAndPath(e.getKey().getNamespace(), path.substring(0, path.length() - 6) + ".png");
				if (atlasTextures.contains(base) || resources.getResource(base).isEmpty()) continue;
				Pixels pixels = readImage(e.getKey(), e.getValue());
				if (pixels != null) prepared.add(new PendingSingle(base, pixels, path.endsWith("_n.png")));
			}
			return prepared;
		}, executor).exceptionally(failure -> {
			PathTracerClient.LOGGER.warn("Standalone LabPBR preparation failed", failure);
			return List.of();
		});
		work.add(singlePreparation);
		return CompletableFuture.allOf(work.toArray(CompletableFuture[]::new));
	}

	void publishReload() {
		invalidateSingles();
		neutralN();
		neutralS();
		if (singlePreparation == null) return;
		List<PendingSingle> prepared = singlePreparation.join();
		singlePreparation = null;
		for (PendingSingle map : prepared) {
			Pair previous = singles.get(map.base);
			Img image = queueImage(map.pixels);
			singles.put(map.base, map.normal
					? new Pair(image, previous == null ? null : previous.specular)
					: new Pair(previous == null ? null : previous.normal, image));
		}
		PathTracerClient.LOGGER.info("[pathtracer] preloaded {} standalone LabPBR maps", prepared.size());
	}

	public void update(VkCommandBuffer cb) {
		prepareAtlases();
		for (LabPbrAtlas a : atlases.values()) a.update(cb);
		if (uploads.isEmpty()) return;
		for (var upload : uploads.entrySet()) {
			Img img = upload.getKey();
			Buf staging = upload.getValue();
			img.toGeneral(cb);
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
				region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
				region.imageExtent().set(img.width, img.height, 1);
				vkCmdCopyBufferToImage(cb, staging.handle, img.image, VK_IMAGE_LAYOUT_GENERAL, region);
			}
			ring.retire(staging);
		}
		uploads.clear();
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT);
	}

	@Override
	public void close() {
		atlasWorker.shutdownNow();
		for (LabPbrAtlas a : atlases.values()) a.close();
		for (Pair p : singles.values()) {
			if (p == null) continue;
			if (p.normal != null) p.normal.close();
			if (p.specular != null) p.specular.close();
		}
		for (Buf staging : uploads.values()) {
			staging.close();
		}
		if (neutralN != null) neutralN.close();
		if (neutralS != null) neutralS.close();
	}
}
