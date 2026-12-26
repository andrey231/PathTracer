package dev.pathtracer.core.render;

import com.google.gson.JsonObject;
import dev.pathtracer.core.render.TraceProfiler.CachePass;
import dev.pathtracer.core.render.TraceProfiler.Pass;
import dev.pathtracer.core.vk.*;
import dev.pathtracer.mc.PathTracerClient;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.file.Path;

import static dev.pathtracer.core.render.FrameUniformWriter.FOG_TILE;
import static dev.pathtracer.core.render.LightingBuffers.RR_CACHE_UPDATES;
import static dev.pathtracer.core.render.TraceLayout.*;
import static org.lwjgl.vulkan.VK13.*;

public final class TraceRenderer implements AutoCloseable {
	private final TraceProfiler profiler;

	public double rrQueueFraction() {
		return profiler.queueFraction();
	}

	public void addPassTimings(JsonObject timings) {
		profiler.addTimings(timings);
	}

	public static final int UBO_BYTES = FrameUniforms.BYTES;

	public static final int MAX_TEXTURES = 3 * 1024;
	private static final int CACHE_UPDATES = 4096;
	private static final int CACHE_UPDATE_WIDTH = 512;

	private final VkCtx ctx;
	private final FrameRing ring;
	private final TraceDescriptors descriptors;
	private final TracePipelines pipelines;
	private final DynamicLights dynamicLights;
	private final AcesLut acesLut, hdrLut;
	private Img preciseOutput;
	private Img output;
	private boolean outputNeedsLayout;
	private int frameIndex;
	private final LightingBuffers lighting;
	private final FrameHistory cameraHistory = new FrameHistory();
	private int cacheEpoch = 1;
	private NgxRayReconstruction rr;
	private boolean rrFailed, rrActive;

	public boolean restirDiActive() {
		return lighting.restirDiActive();
	}

	public boolean restirGiActive() {
		return lighting.restirGiActive();
	}

	public int renderWidth() {
		if (output == null) return 0;

		return rrActive ? lighting.width() : output.width;
	}

	public int renderHeight() {
		if (output == null) return 0;

		return rrActive ? lighting.height() : output.height;
	}

	public boolean rayReconstructionActive() { return rrActive; }

	public void resetWorldCache() {
		cacheEpoch++;
		resetHistory();
	}

	public long worldCacheBytes() {
		return lighting.worldCacheBytes();
	}

	public void resetHistory() { cameraHistory.reset(); }

	public long giBufferBytes() {
		return lighting.giBufferBytes();
	}

	public static byte[] prepareLut(boolean hdr) {
		return AcesLut.read(hdr);
	}

	public boolean needsLutUpload() { return acesLut.needsUpload() || hdrLut.needsUpload(); }

	public void uploadLut(VkCommandBuffer cb) {
		acesLut.upload(cb);
		hdrLut.upload(cb);
	}

	public record PresentationWorld(long sdrView, long preciseView, int width, int height) {}

	public PresentationWorld presentationWorld() {
		return preciseOutput == null || output == null ? null : new PresentationWorld(output.view, preciseOutput.view, output.width, output.height);
	}

	public TraceRenderer(VkCtx ctx, FrameRing ring, byte[] lut, byte[] hdrTable, Path cache) {
		this.ctx = ctx;
		this.ring = ring;
		descriptors = new TraceDescriptors(ctx);
		pipelines = new TracePipelines(ctx, ring, descriptors.pipelineLayout(), cache);

		try {
			profiler = new TraceProfiler(ctx);
		} catch (RuntimeException | Error failure) {
			descriptors.close();
			throw failure;
		}

		lighting = new LightingBuffers(ctx, ring, profiler.enabled());

		dynamicLights = new DynamicLights(ctx, ring);

		try {
			dynamicLights.prepare();
			acesLut = new AcesLut(ctx, ring, lut);

			try {
				hdrLut = new AcesLut(ctx, ring, hdrTable);
			} catch (RuntimeException | Error failure) {
				acesLut.close();
				throw failure;
			}
		} catch (RuntimeException | Error failure) {
			dynamicLights.close();
			profiler.close();
			descriptors.close();
			throw failure;
		}
	}

	public boolean hasPipeline() {
		return pipelines.ready();
	}

	public float pipelineProgress() {
		return pipelines.progress();
	}

	public void setShader(ByteBuffer spirv) {
		prepareShader(spirv);
		publishShader();
	}

	public void prepareShader(ByteBuffer spirv) {
		pipelines.prepare(spirv);
	}

	public void publishShader() {
		pipelines.publish();
		resetWorldCache();
	}

	public boolean record(VkCommandBuffer cb, int slot, long tlas, long sectionTable, LightGrid lights, FrameParams f,
			int anchorX, int anchorY, int anchorZ, LongList textureViews, FloatArrayList emitters) {
		if (!pipelines.ready() || tlas == 0 || f.albedoView == 0 || f.normalView == 0 || f.specularView == 0 || f.cloudView == 0
				|| f.causticsView == 0) return false;
		ensureOutput(cb, f.width, f.height);
		uploadLut(cb);
		if (preciseOutput == null || preciseOutput.width != f.width || preciseOutput.height != f.height) {
			ring.retire(preciseOutput);
			preciseOutput = new Img(ctx, f.width, f.height, VK_FORMAT_R16G16B16A16_SFLOAT,
					VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
			preciseOutput.toGeneral(cb);
		}
		boolean fog = f.volumetricFog && !f.underwater;
		boolean diffuseGi = f.diffuseGi;
		boolean specularGi = f.specularGi;
		boolean indirect = diffuseGi || specularGi;
		boolean useRr = indirect && f.rayReconstruction && NgxRayReconstruction.requested() && !rrFailed;
		DlssMode mode = useRr ? f.dlss : DlssMode.DLAA;
		int renderWidth = mode.inputSize(f.width);
		int renderHeight = mode.inputSize(f.height);
		boolean previousRr = rrActive;
		boolean resetRr = !previousRr || !cameraHistory.valid();
		rrActive = false;
		if (useRr) {
			try {
				if (rr == null) rr = new NgxRayReconstruction(ctx);
				if (rr.prepare(cb, renderWidth, renderHeight, f.width, f.height, mode)) {
					resetRr = true;
					resetHistory();
				}
			} catch (Throwable failure) {
				disableRr(failure);
				useRr = false;
				mode = DlssMode.DLAA;
				renderWidth = f.width;
				renderHeight = f.height;
			}
		}
		if (useRr != previousRr) resetHistory();
		int fogWidth = Math.ceilDiv(renderWidth, FOG_TILE);
		int fogHeight = Math.ceilDiv(renderHeight, FOG_TILE);
		lighting.prepareFog(slot, fogWidth, fogHeight, fog);
		boolean halfResRr = useRr && diffuseGi && f.halfResRrGi;

		if (lighting.prepareGi(renderWidth, renderHeight, f, useRr && !halfResRr)) {
			resetHistory();
		}

		boolean cacheEnabled = diffuseGi && f.worldGiCache && !halfResRr && (f.rrProfileMask == 0 || (f.rrProfileMask & 64) != 0);
		if (cacheEnabled) ensureWorldCache(cb);

		FrameUniforms u = descriptors.uniforms(slot);
		dynamicLights.upload(slot, u, f, anchorX, anchorY, anchorZ, emitters);
		FrameUniformWriter.scene(u, f, anchorX, anchorY, anchorZ, frameIndex);
		FrameUniformWriter.grid(u, lights, slot, anchorX, anchorY, anchorZ, f.renderDistanceBlocks);
		FrameUniformWriter.sampling(u, f, mode, frameIndex, cacheEnabled, useRr, cameraHistory.valid());
		u.sectionsAddr(sectionTable);
		u.cacheAnchorEpoch(anchorX, anchorY, anchorZ, cacheEpoch);
		bindStars(u);
		lighting.writeAddresses(u, slot, frameIndex, f, cacheEnabled);

		if (indirect) {
			cameraHistory.write(u, f, lights.publishedLightRevision());
			u.frameIndex(frameIndex);
		}

		descriptors.update(slot, tlas, f, textureViews, output, preciseOutput, acesLut, hdrLut, useRr ? rr : null);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			descriptors.bind(cb, stack, slot);
			profiler.beginFrame(cb, slot);

			if (fog) {
				pipelines.dispatch(cb, INTEGRATE_FOG, fogWidth, fogHeight);
				lightingBarrier(cb);
			}

			if (useRr) lightingBarrier(cb);
			pipelines.dispatch(cb, indirect ? TRACE_PRIMARY : DIRECT_ONLY, renderWidth, renderHeight);
			profiler.endPass(cb, slot, Pass.PRIMARY);

			if (useRr) {
				if (!recordReconstruction(cb, stack, slot, f, mode, resetRr, cacheEnabled, halfResRr)) {
					return false;
				}
			} else if (indirect) {
				recordIndirect(cb, slot, f, cacheEnabled);
			} else {
				profiler.skipIndirect(cb, slot);
			}

			copyOutput(cb, stack, f);

			if (profiler.enabled()) {
				long queue = useRr && cacheEnabled ? lighting.queueHandle(frameIndex) : VK_NULL_HANDLE;
				profiler.finishFrame(cb, stack, slot, queue, renderWidth * renderHeight);
			}
		}

		if (indirect) {
			cameraHistory.commit(f, lights.publishedLightRevision());
		} else {
			resetHistory();
		}

		frameIndex++;
		return true;
	}

	private boolean recordReconstruction(VkCommandBuffer cb, MemoryStack stack, int slot, FrameParams f,
			DlssMode mode, boolean resetRr, boolean cacheEnabled, boolean halfResRr) {
		int renderWidth = lighting.width();
		int renderHeight = lighting.height();
		lightingBarrier(cb);
		if (cacheEnabled) {
			profiler.beginCache(cb, slot);
			pipelines.dispatch(cb, TRAIN_RR_CACHE, CACHE_UPDATE_WIDTH, RR_CACHE_UPDATES / CACHE_UPDATE_WIDTH);
			lightingBarrier(cb);
			profiler.endCachePass(cb, slot, CachePass.TRAIN);
			pipelines.dispatch(cb, UPDATE_CACHE, CACHE_UPDATE_WIDTH, RR_CACHE_UPDATES / CACHE_UPDATE_WIDTH);
			lightingBarrier(cb);
			profiler.endCachePass(cb, slot, CachePass.MERGE);
		}

		if (halfResRr) {
			pipelines.dispatch(cb, RR_GATHER, (renderWidth + 1) / 2, (renderHeight + 1) / 2);
			lightingBarrier(cb);
		}

		if (cacheEnabled) {
			pipelines.dispatch(cb, RR_CACHE_INPUT, renderWidth, renderHeight);
			lightingBarrier(cb);
			profiler.endCachePass(cb, slot, CachePass.INPUT);
			pipelines.dispatch(cb, RR_CACHE_MISSES, renderWidth, renderHeight);
			profiler.endCachePass(cb, slot, CachePass.MISSES);
		} else {
			pipelines.dispatch(cb, halfResRr ? RR_UPSAMPLE : RR_INPUT, renderWidth, renderHeight);
		}

		profiler.endPass(cb, slot, Pass.DIFFUSE_OR_RR_INPUTS);
		Vk.fullBarrier(cb);

		try {
			rr.record(cb, f, resetRr || cameraHistory.cameraCut(f), cameraHistory.deltaMs(f),
					mode.jitter(frameIndex, 2), mode.jitter(frameIndex, 3));
			rrActive = true;
		} catch (Throwable failure) {
			disableRr(failure);
			resetHistory();
			return false;
		}

		Vk.fullBarrier(cb);
		profiler.endPass(cb, slot, Pass.SPECULAR_OR_RR_EVALUATE);
		profiler.endPass(cb, slot, Pass.SPATIAL_FILTER);

		descriptors.bind(cb, stack, slot);
		pipelines.dispatch(cb, RR_RESOLVE, f.width, f.height);
		profiler.endPass(cb, slot, Pass.RESOLVE);
		profiler.endPass(cb, slot, Pass.CACHE_UPDATE);
		return true;
	}

	private void recordIndirect(VkCommandBuffer cb, int slot, FrameParams f, boolean cacheEnabled) {
		lightingBarrier(cb);
		int halfWidth = Math.ceilDiv(f.width, 2);
		int halfHeight = Math.ceilDiv(f.height, 2);

		if (f.diffuseGi) pipelines.dispatch(cb, GATHER_DIFFUSE, halfWidth, halfHeight);
		profiler.endPass(cb, slot, Pass.DIFFUSE_OR_RR_INPUTS);
		if (f.specularGi) pipelines.dispatch(cb, GATHER_SPECULAR, halfWidth, halfHeight);
		profiler.endPass(cb, slot, Pass.SPECULAR_OR_RR_EVALUATE);
		lightingBarrier(cb);
		if (f.giDenoise) {
			if (f.diffuseGi) pipelines.dispatch(cb, FILTER_DIFFUSE, halfWidth, halfHeight);
			if (f.specularGi) pipelines.dispatch(cb, FILTER_SPECULAR, halfWidth, halfHeight);
			lightingBarrier(cb);
		}
		profiler.endPass(cb, slot, Pass.SPATIAL_FILTER);
		pipelines.dispatch(cb, RESOLVE, f.width, f.height);
		profiler.endPass(cb, slot, Pass.RESOLVE);
		if (cacheEnabled) pipelines.dispatch(cb, UPDATE_CACHE, CACHE_UPDATE_WIDTH, CACHE_UPDATES / CACHE_UPDATE_WIDTH);
		profiler.endPass(cb, slot, Pass.CACHE_UPDATE);
	}

	private void copyOutput(VkCommandBuffer cb, MemoryStack stack, FrameParams f) {
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_TRANSFER_BIT | VK_PIPELINE_STAGE_2_BLIT_BIT, VK_ACCESS_2_TRANSFER_READ_BIT);

		if (f.targetFormat == output.format) {
			VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
			region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.extent().set(f.width, f.height, 1);
			vkCmdCopyImage(cb, output.image, VK_IMAGE_LAYOUT_GENERAL, f.targetImage, VK_IMAGE_LAYOUT_GENERAL, region);
		} else {
			VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
			region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.srcOffsets(1).set(f.width, f.height, 1);
			region.dstOffsets(1).set(f.width, f.height, 1);
			vkCmdBlitImage(cb, output.image, VK_IMAGE_LAYOUT_GENERAL, f.targetImage, VK_IMAGE_LAYOUT_GENERAL, region, VK_FILTER_NEAREST);
		}
	}

	private void disableRr(Throwable failure) {
		rrFailed = true;
		PathTracerClient.LOGGER.warn("NGX Ray Reconstruction unavailable; using the built-in denoiser", failure);
	}

	private static void lightingBarrier(VkCommandBuffer cb) {
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT);
	}

	private void ensureWorldCache(VkCommandBuffer cb) {
		long cache = lighting.allocateWorldCache();
		if (cache == VK_NULL_HANDLE) return;

		vkCmdFillBuffer(cb, cache, 0, VK_WHOLE_SIZE, 0);
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT);
	}

	public void prepareOutput(int w, int h) {
		if (w <= 0 || h <= 0 || output != null && output.width == w && output.height == h) return;
		Img replacement = new Img(ctx, w, h, VK_FORMAT_R8G8B8A8_UNORM,
				VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
		ring.retire(output);
		output = replacement;
		outputNeedsLayout = true;
	}

	private void ensureOutput(VkCommandBuffer cb, int w, int h) {
		prepareOutput(w, h);
		if (outputNeedsLayout) {
			output.toGeneral(cb);
			outputNeedsLayout = false;
		}
	}

	private void bindStars(FrameUniforms u) {
		if (stars == null && VanillaStars.words() != null) {
			int[] words = VanillaStars.words();
			stars = Buf.dynamic(ctx, (long) words.length * Integer.BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			MemoryUtil.memIntBuffer(stars.mapped, words.length).put(words);
		}

		u.starsAddr(stars == null ? 0L : stars.address);
	}

	private Buf stars;

	@Override
	public void close() {
		profiler.close();
		if (rr != null) rr.close();
		if (stars != null) stars.close();
		pipelines.close();
		descriptors.close();
		if (output != null) output.close();
		lighting.close();

		dynamicLights.close();
		acesLut.close();
		hdrLut.close();
		if (preciseOutput != null) preciseOutput.close();
	}
}
