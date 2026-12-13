package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.*;
import dev.pathtracer.mc.PathTracerClient;
import org.joml.Matrix4f;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK13.*;

public final class TraceRenderer implements AutoCloseable {
	private static final String[] PASS_TIMING_NAMES = {
			"primary", "diffuse_or_rr_inputs", "specular_or_rr_evaluate",
			"spatial_filter", "resolve", "cache_update", "copy"
	};
	private final GpuTimers passTimers;

	public void addPassTimings(com.google.gson.JsonObject timings) {
		if (passTimers == null) return;

		for (int i = 0; i < PASS_TIMING_NAMES.length; i++) {
			timings.addProperty(PASS_TIMING_NAMES[i], passTimers.ms(i));
		}
	}

	private void markPass(VkCommandBuffer cb, int slot, int index) {
		if (passTimers != null) passTimers.mark(cb, slot, index);
	}
	public static final int UBO_BYTES = 624;

	public static final int MAX_TEXTURES = 3 * 1024;
	private static final int LOCAL_SIZE = 8;
	private static final int TRACE_PRIMARY = 0, GATHER_DIFFUSE = 1, RESOLVE = 2, DIRECT_ONLY = 3;
	private static final int UPDATE_CACHE = 4, GATHER_SPECULAR = 5, FILTER_DIFFUSE = 6, FILTER_SPECULAR = 7;
	private static final int RR_INPUT = 8, RR_RESOLVE = 9;
	private static final int RR_BINDING = 11, RR_IMAGES = 8;
	private static final int MAX_DYNAMIC_LIGHTS = 16;
	private static final int CACHE_CAPACITY = 1 << 17;
	private static final int CACHE_UPDATES = 4096;
	private static final int CACHE_ENTRY_BYTES = 64;
	private static final int CACHE_UPDATE_WIDTH = 512;

	private final VkCtx ctx;
	private final FrameRing ring;
	private final long setLayout;
	private final long pipelineLayout;
	private final long descriptorPool;
	private final long[] sets = new long[FrameRing.SLOTS];
	private final Buf[] ubo = new Buf[FrameRing.SLOTS];
	private final Buf[] dynamicLights = new Buf[FrameRing.SLOTS];
	private final long sampler;
	private final AcesLut acesLut, hdrLut;
	private Img preciseOutput;
	private long[] pipelines;
	private Img output;
	private boolean outputNeedsLayout;
	private int frameIndex;
	private Buf surfaces;
	private final Buf[] history = new Buf[2];
	private final Buf[] specularHistory = new Buf[2];
	private final Matrix4f previousProjection = new Matrix4f();
	private final Matrix4f previousInverseProjection = new Matrix4f();
	private Buf filteredDiffuse, filteredSpecular;
	private double previousX, previousY, previousZ;
	private float previousTime;
	private boolean historyValid;
	private int giWidth, giHeight;
	private int cacheEpoch = 1, previousLightRevision;
	private Buf worldCache, cacheUpdates;
	private NgxRayReconstruction rr;
	private boolean rrFailed, rrActive;

	public boolean rayReconstructionActive() { return rrActive; }

	public void resetWorldCache() {
		cacheEpoch++;
		resetHistory();
	}

	public long worldCacheBytes() {
		return worldCache == null ? 0 : worldCache.size + cacheUpdates.size;
	}

	public void resetHistory() { historyValid = false; }

	public long giBufferBytes() {
		if (surfaces == null) return 0;
		long bytes = surfaces.size + history[0].size + history[1].size;
		if (specularHistory[0] != null) bytes += 2 * specularHistory[0].size;
		if (filteredDiffuse != null) bytes += filteredDiffuse.size;
		if (filteredSpecular != null) bytes += filteredSpecular.size;
		return bytes;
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

	public TraceRenderer(VkCtx ctx, FrameRing ring, byte[] lut, byte[] hdrTable) {
		passTimers = Boolean.getBoolean("pathtracer.profilePasses") ? new GpuTimers(ctx, PASS_TIMING_NAMES.length + 1) : null;
		this.ctx = ctx;
		this.ring = ring;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(RR_BINDING + RR_IMAGES, stack);
			b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(3).binding(3).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(4).binding(4).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(5).binding(5).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(6).binding(6).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(7).binding(7).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(MAX_TEXTURES).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(8).binding(8).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(9).binding(9).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(10).binding(10).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			var bindingFlags = stack.callocInt(b.capacity());
			bindingFlags.put(7, VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT);
			bindingFlags.put(9, VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT);
			for (int i = RR_BINDING; i < b.capacity(); i++) {
				b.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
						.stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
				bindingFlags.put(i, VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT);
			}

			VkDescriptorSetLayoutBindingFlagsCreateInfo flags = VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack).sType$Default()
					.pBindingFlags(bindingFlags);
			LongBuffer p = stack.mallocLong(1);
			var setInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pNext(flags).pBindings(b);
			Vk.check(vkCreateDescriptorSetLayout(ctx.device, setInfo, null, p), "set layout");
			setLayout = p.get(0);
			var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout));
			Vk.check(vkCreatePipelineLayout(ctx.device, layoutInfo, null, p), "pipeline layout");
			pipelineLayout = p.get(0);

			VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(4, stack);
			sizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(FrameRing.SLOTS);
			sizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount((2 + RR_IMAGES) * FrameRing.SLOTS);
			sizes.get(2).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount((6 + MAX_TEXTURES) * FrameRing.SLOTS);
			sizes.get(3).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(FrameRing.SLOTS);
			Vk.check(vkCreateDescriptorPool(ctx.device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
					.maxSets(FrameRing.SLOTS).pPoolSizes(sizes), null, p), "descriptor pool");
			descriptorPool = p.get(0);
			LongBuffer layouts = stack.mallocLong(FrameRing.SLOTS);
			for (int i = 0; i < FrameRing.SLOTS; i++) layouts.put(i, setLayout);
			LongBuffer out = stack.mallocLong(FrameRing.SLOTS);
			Vk.check(vkAllocateDescriptorSets(ctx.device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
					.descriptorPool(descriptorPool).pSetLayouts(layouts), out), "descriptor sets");
			for (int i = 0; i < FrameRing.SLOTS; i++) {
				sets[i] = out.get(i);
				ubo[i] = Buf.dynamic(ctx, UBO_BYTES, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
				dynamicLights[i] = Buf.dynamic(ctx, MAX_DYNAMIC_LIGHTS * LightGrid.LIGHT_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			}

			Vk.check(vkCreateSampler(ctx.device, VkSamplerCreateInfo.calloc(stack).sType$Default()
					.magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
					.mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR)
					.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
					.maxLod(VK_LOD_CLAMP_NONE), null, p), "sampler");
			sampler = p.get(0);
		}
		acesLut = new AcesLut(ctx, ring, lut);
		hdrLut = new AcesLut(ctx, ring, hdrTable);
	}

	public boolean hasPipeline() {
		return pipelines != null;
	}

	public void setShader(ByteBuffer spirv) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer p = stack.mallocLong(1);
			Vk.check(vkCreateShaderModule(ctx.device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, p), "shader module");
			long module = p.get(0);
			int count = RR_RESOLVE + 1;
			VkComputePipelineCreateInfo.Buffer descriptions = VkComputePipelineCreateInfo.calloc(count, stack);
			var entry = VkSpecializationMapEntry.calloc(1, stack).constantID(0).offset(0).size(Integer.BYTES);
			ByteBuffer passValue = stack.malloc(count * Integer.BYTES);
			for (int pass = 0; pass < count; pass++) {
				VkComputePipelineCreateInfo description = descriptions.get(pass).sType$Default().layout(pipelineLayout);
				ByteBuffer data = passValue.slice(pass * Integer.BYTES, Integer.BYTES);
				passValue.putInt(pass * Integer.BYTES, pass);
				var specialization = VkSpecializationInfo.calloc(stack).pMapEntries(entry).pData(data);
				description.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module)
						.pName(stack.UTF8("main")).pSpecializationInfo(specialization);
			}
			LongBuffer handles = stack.callocLong(count);
			int result = vkCreateComputePipelines(ctx.device, VK_NULL_HANDLE, descriptions, null, handles);
			vkDestroyShaderModule(ctx.device, module, null);
			long[] replacement = new long[count];
			handles.get(replacement);
			if (result != VK_SUCCESS) {
				destroyPipelines(replacement);
				Vk.check(result, "vkCreateComputePipelines");
			}
			long[] old = pipelines;
			if (old != null) ring.retire(() -> destroyPipelines(old));
			pipelines = replacement;
			resetWorldCache();
		}
	}

	public boolean record(VkCommandBuffer cb, int slot, long tlas, long sectionTable, LightGrid lights, FrameParams f,
			int anchorX, int anchorY, int anchorZ, LongList textureViews, boolean hdr, boolean diffuseGi,
			boolean useWorldCache, boolean sampleGiLights, boolean specularGi, boolean giDenoise,
			boolean rayReconstruction, FloatArrayList emitters) {
		if (pipelines == null || tlas == 0 || f.albedoView == 0 || f.normalView == 0 || f.specularView == 0 || f.cloudView == 0) return false;
		ensureOutput(cb, f.width, f.height);
		uploadLut(cb);
		if (preciseOutput == null || preciseOutput.width != f.width || preciseOutput.height != f.height) {
			ring.retire(preciseOutput);
			preciseOutput = new Img(ctx, f.width, f.height, VK_FORMAT_R16G16B16A16_SFLOAT,
					VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
			preciseOutput.toGeneral(cb);
		}
		boolean indirect = diffuseGi || specularGi;
		boolean useRr = indirect && rayReconstruction && NgxRayReconstruction.requested() && !rrFailed;
		boolean previousRr = rrActive;
		boolean resetRr = !previousRr || !historyValid;
		rrActive = false;
		if (useRr) {
			try {
				if (rr == null) rr = new NgxRayReconstruction(ctx);
				resetRr |= rr.prepare(cb, f.width, f.height);
			} catch (Throwable failure) {
				disableRr(failure);
				useRr = false;
			}
		}
		if (!useRr && previousRr) resetHistory();
		if (indirect) ensureGiBuffers(f.width, f.height, specularGi, giDenoise && diffuseGi, giDenoise && specularGi);
		else resetHistory();
		boolean cacheEnabled = diffuseGi && useWorldCache && !useRr;
		if (cacheEnabled) ensureWorldCache(cb);
		writeUbo(slot, lights, f, anchorX, anchorY, anchorZ, sectionTable, hdr, diffuseGi, cacheEnabled, sampleGiLights, specularGi, giDenoise);
		writeEmitters(slot, f, anchorX, anchorY, anchorZ, emitters);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkWriteDescriptorSetAccelerationStructureKHR asInfo = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).sType$Default()
					.pAccelerationStructures(stack.longs(tlas));
			int nTex = Math.min(textureViews.size(), MAX_TEXTURES);
			VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc((nTex > 0 ? 11 : 10)
					+ (useRr ? RR_IMAGES : 0), stack);
			w.get(0).sType$Default().dstSet(sets[slot]).dstBinding(0).descriptorCount(1)
					.descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).pNext(asInfo);
			w.get(1).sType$Default().dstSet(sets[slot]).dstBinding(1).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
					.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(output.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			long[] views = {f.albedoView, f.normalView, f.specularView};
			for (int i = 0; i < 3; i++) {
				w.get(2 + i).sType$Default().dstSet(sets[slot]).dstBinding(2 + i).descriptorCount(1)
						.descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
						.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(sampler).imageView(views[i]).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			}
			w.get(5).sType$Default().dstSet(sets[slot]).dstBinding(5).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
					.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(ubo[slot].handle).offset(0).range(UBO_BYTES));
			w.get(6).sType$Default().dstSet(sets[slot]).dstBinding(6).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(sampler).imageView(f.cloudView).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			if (nTex > 0) {
				VkDescriptorImageInfo.Buffer texInfos = VkDescriptorImageInfo.calloc(nTex, stack);
				for (int i = 0; i < nTex; i++) {
					texInfos.get(i).sampler(sampler).imageView(textureViews.getLong(i)).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
				}
				w.get(7).sType$Default().dstSet(sets[slot]).dstBinding(7).dstArrayElement(0).descriptorCount(nTex)
						.descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(texInfos);
			}
			int next = nTex > 0 ? 8 : 7;
			w.get(next++).sType$Default().dstSet(sets[slot]).dstBinding(8).descriptorCount(1)
					.descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(acesLut.sampler).imageView(acesLut.view())
							.imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			w.get(next++).sType$Default().dstSet(sets[slot]).dstBinding(10).descriptorCount(1)
					.descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
					.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(hdrLut.sampler).imageView(hdrLut.view())
							.imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			w.get(next++).sType$Default().dstSet(sets[slot]).dstBinding(9).descriptorCount(1)
					.descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
					.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(preciseOutput.view)
							.imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			if (useRr) {
				for (int i = 0; i < RR_IMAGES; i++) {
					w.get(next++).sType$Default().dstSet(sets[slot]).dstBinding(RR_BINDING + i).descriptorCount(1)
							.descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
							.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(rr.textures[i].view)
									.imageLayout(VK_IMAGE_LAYOUT_GENERAL));
				}
			}
			vkUpdateDescriptorSets(ctx.device, w, null);

			vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(sets[slot]), null);
			if (passTimers != null) passTimers.beginSlot(cb, slot);
			markPass(cb, slot, 0);
			dispatch(cb, indirect ? TRACE_PRIMARY : DIRECT_ONLY, f.width, f.height);
			markPass(cb, slot, 1);
			if (useRr) {
				lightingBarrier(cb);
				dispatch(cb, RR_INPUT, f.width, f.height);
				markPass(cb, slot, 2);
				Vk.fullBarrier(cb);
				try {
					float deltaMs = Math.clamp((f.timeSeconds - previousTime) * 1000.0f, 0.1f, 1000f);
					double dx = previousX - f.camX, dy = previousY - f.camY, dz = previousZ - f.camZ;
					rr.record(cb, resetRr || dx * dx + dy * dy + dz * dz >= 256.0, deltaMs);
					rrActive = true;
				} catch (Throwable failure) {
					disableRr(failure);
				}
				Vk.fullBarrier(cb);
				markPass(cb, slot, 3);
				markPass(cb, slot, 4);

				vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(sets[slot]), null);
				dispatch(cb, rrActive ? RR_RESOLVE : DIRECT_ONLY, f.width, f.height);
				markPass(cb, slot, 5);
				markPass(cb, slot, 6);
			} else if (indirect) {
				lightingBarrier(cb);
				int halfWidth = (f.width + 1) / 2, halfHeight = (f.height + 1) / 2;
				if (diffuseGi) dispatch(cb, GATHER_DIFFUSE, halfWidth, halfHeight);
				markPass(cb, slot, 2);
				if (specularGi) dispatch(cb, GATHER_SPECULAR, halfWidth, halfHeight);
				markPass(cb, slot, 3);
				lightingBarrier(cb);
				if (giDenoise) {
					if (diffuseGi) dispatch(cb, FILTER_DIFFUSE, halfWidth, halfHeight);
					if (specularGi) dispatch(cb, FILTER_SPECULAR, halfWidth, halfHeight);
					lightingBarrier(cb);
				}
				markPass(cb, slot, 4);
				dispatch(cb, RESOLVE, f.width, f.height);
				markPass(cb, slot, 5);
				if (cacheEnabled) dispatch(cb, UPDATE_CACHE, CACHE_UPDATE_WIDTH, CACHE_UPDATES / CACHE_UPDATE_WIDTH);
				markPass(cb, slot, 6);
			} else if (passTimers != null) {
				for (int index = 2; index <= 6; index++) {
					markPass(cb, slot, index);
				}
			}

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
			markPass(cb, slot, 7);
		}
		if (indirect) {
			f.invViewProj.invert(previousProjection);
			previousInverseProjection.set(f.invViewProj);
			previousX = f.camX;
			previousY = f.camY;
			previousZ = f.camZ;
			previousTime = f.timeSeconds;
			previousLightRevision = lights.publishedLightRevision();
			historyValid = !useRr || rrActive;
		}
		frameIndex++;
		return true;
	}

	private void dispatch(VkCommandBuffer cb, int pass, int w, int h) {
		vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines[pass]);
		vkCmdDispatch(cb, (w + LOCAL_SIZE - 1) / LOCAL_SIZE, (h + LOCAL_SIZE - 1) / LOCAL_SIZE, 1);
	}

	private void disableRr(Throwable failure) {
		rrFailed = true;
		PathTracerClient.LOGGER.warn("NGX Ray Reconstruction unavailable; using the built-in denoiser", failure);
	}

	private static void lightingBarrier(VkCommandBuffer cb) {
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT);
	}

	private void ensureWorldCache(VkCommandBuffer cb) {
		if (worldCache != null) return;
		worldCache = Buf.device(ctx, (long) CACHE_CAPACITY * CACHE_ENTRY_BYTES,
				VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT);
		cacheUpdates = Buf.device(ctx, (long) CACHE_UPDATES * CACHE_ENTRY_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		vkCmdFillBuffer(cb, worldCache.handle, 0, VK_WHOLE_SIZE, 0);
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_READ_BIT | VK_ACCESS_2_SHADER_WRITE_BIT);
	}

	private void ensureGiBuffers(int width, int height, boolean specularGi, boolean filterDiffuse, boolean filterSpecular) {
		long historyPixels = ((width + 1L) / 2) * ((height + 1L) / 2);
		if (width != giWidth || height != giHeight) {
			ring.retire(surfaces);
			surfaces = Buf.device(ctx, (long) width * height * 64, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			for (int i = 0; i < history.length; i++) {
				ring.retire(history[i]);
				history[i] = Buf.device(ctx, historyPixels * 32, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
				ring.retire(specularHistory[i]);
				specularHistory[i] = null;
			}
			ring.retire(filteredDiffuse);
			ring.retire(filteredSpecular);
			filteredDiffuse = filteredSpecular = null;
			giWidth = width;
			giHeight = height;
			resetHistory();
		}
		if (specularGi && specularHistory[0] == null) {
			for (int i = 0; i < specularHistory.length; i++)
				specularHistory[i] = Buf.device(ctx, historyPixels * 32, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			resetHistory();
		}
		if (filterDiffuse && filteredDiffuse == null)
			filteredDiffuse = Buf.device(ctx, historyPixels * 16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		if (filterSpecular && filteredSpecular == null)
			filteredSpecular = Buf.device(ctx, historyPixels * 16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
	}

	private void writeEmitters(int slot, FrameParams f, int ax, int ay, int az, FloatArrayList emitters) {
		int count = Math.min(emitters.size() / 6, MAX_DYNAMIC_LIGHTS);
		long dst = dynamicLights[slot].mapped;
		float ox = (float) (f.camX - ax), oy = (float) (f.camY - ay), oz = (float) (f.camZ - az);
		for (int i = 0; i < count; i++, dst += LightGrid.LIGHT_BYTES) {
			int src = i * 6;
			putVec4(dst, emitters.getFloat(src) + ox, emitters.getFloat(src + 1) + oy, emitters.getFloat(src + 2) + oz, 7.0f);
			putVec4(dst + 16, emitters.getFloat(src + 3), emitters.getFloat(src + 4), emitters.getFloat(src + 5), 0);
		}
		MemoryUtil.memPutLong(ubo[slot].mapped + 416, dynamicLights[slot].address);
		MemoryUtil.memPutInt(ubo[slot].mapped + 424, count);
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

	private void writeUbo(int slot, LightGrid lights, FrameParams f, int ax, int ay, int az, long sectionTable,
			boolean hdr, boolean diffuseGi, boolean useWorldCache, boolean sampleGiLights, boolean specularGi,
			boolean giDenoise) {
		long p = ubo[slot].mapped;
		f.invViewProj.getToAddress(p);
		putVec4(p + 64, (float) (f.camX - ax), (float) (f.camY - ay), (float) (f.camZ - az), f.thunder);
		putVec4(p + 80, f.sunDir.x, f.sunDir.y, f.sunDir.z, f.celestial);
		putVec4(p + 96, f.moonDir.x, f.moonDir.y, f.moonDir.z, f.moonBrightness * f.celestial);
		putVec4(p + 112, f.skyColor.x, f.skyColor.y, f.skyColor.z, f.rainBrightness);
		putVec4(p + 128, f.sunsetColor.x, f.sunsetColor.y, f.sunsetColor.z, f.sunsetColor.w);
		MemoryUtil.memPutInt(p + 144, lights.originX(slot) - (ax >> 4));
		MemoryUtil.memPutInt(p + 148, lights.originY(slot) - (ay >> 4));
		MemoryUtil.memPutInt(p + 152, lights.originZ(slot) - (az >> 4));
		MemoryUtil.memPutInt(p + 156, 0);
		MemoryUtil.memPutInt(p + 160, lights.dimX(slot));
		MemoryUtil.memPutInt(p + 164, lights.dimY(slot));
		MemoryUtil.memPutInt(p + 168, lights.dimZ(slot));
		MemoryUtil.memPutInt(p + 172, lights.lightCount(slot));
		putVec4(p + 176, f.timeSeconds, frameIndex, f.dimension, f.starBrightness);
		MemoryUtil.memPutInt(p + 192, f.width);
		MemoryUtil.memPutInt(p + 196, f.height);
		MemoryUtil.memPutInt(p + 200, hdr ? 1 : 0);
		int giFlags = (useWorldCache ? 1 : 0) | (sampleGiLights ? 2 : 0) | (specularGi ? 4 : 0)
				| (diffuseGi ? 8 : 0) | (giDenoise ? 16 : 0) | (f.secondBounce ? 32 : 0);
		MemoryUtil.memPutInt(p + 204, giFlags);
		putVec4(p + 528, f.sunUv.x, f.sunUv.y, f.sunUv.z, f.sunUv.w);
		MemoryUtil.memPutInt(p + 544, f.sunTexture);
		MemoryUtil.memPutInt(p + 548, f.weather ? 1 : 0);
		MemoryUtil.memPutInt(p + 552, f.diffuseRays);

		MemoryUtil.memPutInt(p + 556, 1);
		MemoryUtil.memPutFloat(p + 560, 2.0f);
		MemoryUtil.memPutInt(p + 564, f.underwater ? 1 : 0);
		MemoryUtil.memPutFloat(p + 568, f.starAngle);
		MemoryUtil.memPutFloat(p + 572, f.waterFogStart);
		putVec4(p + 576, f.moonUv.x, f.moonUv.y, f.moonUv.z, f.moonUv.w);
		if (stars == null && VanillaStars.words() != null) {
			int[] words = VanillaStars.words();
			stars = Buf.dynamic(ctx, (long) words.length * Integer.BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			MemoryUtil.memIntBuffer(stars.mapped, words.length).put(words);
		}
		MemoryUtil.memPutLong(p + 592, stars == null ? 0 : stars.address);

		putVec4(p + 600, f.waterFogColor.x, f.waterFogColor.y, f.waterFogColor.z, f.waterFogEnd);
		MemoryUtil.memPutFloat(p + 616, Math.floorMod(ax, 64));
		MemoryUtil.memPutFloat(p + 620, Math.floorMod(az, 64));
		MemoryUtil.memPutLong(p + 208, sectionTable);
		MemoryUtil.memPutLong(p + 216, lights.lightsAddress(slot));
		MemoryUtil.memPutLong(p + 224, lights.cellsAddress(slot));
		MemoryUtil.memPutLong(p + 232, lights.indicesAddress(slot));

		putVec4(p + 240, f.cloudOffsetX, f.cloudOffsetZ, (float) (f.cloudBottomY - ay), f.cloudMode);
		putVec4(p + 256, f.cloudColor.x, f.cloudColor.y, f.cloudColor.z, f.cloudRange);
		if (!diffuseGi && !specularGi) return;
		previousProjection.getToAddress(p + 272);
		previousInverseProjection.getToAddress(p + 448);
		if (giDenoise && diffuseGi) MemoryUtil.memPutLong(p + 512, filteredDiffuse.address);
		if (giDenoise && specularGi) MemoryUtil.memPutLong(p + 520, filteredSpecular.address);
		float dx = (float) (f.camX - previousX), dy = (float) (f.camY - previousY), dz = (float) (f.camZ - previousZ);
		boolean reuse = historyValid && previousLightRevision == lights.publishedLightRevision()
				&& Math.abs(f.timeSeconds - previousTime) < 0.5f && dx * dx + dy * dy + dz * dz < 256;
		putVec4(p + 336, dx, dy, dz, reuse ? 1 : 0);
		int current = frameIndex & 1;
		MemoryUtil.memPutLong(p + 352, surfaces.address);
		MemoryUtil.memPutLong(p + 360, history[current].address);
		MemoryUtil.memPutLong(p + 368, history[current ^ 1].address);
		MemoryUtil.memPutInt(p + 376, frameIndex);
		if (specularGi) {
			MemoryUtil.memPutLong(p + 432, specularHistory[current].address);
			MemoryUtil.memPutLong(p + 440, specularHistory[current ^ 1].address);
		}
		if (useWorldCache) {
			MemoryUtil.memPutLong(p + 384, worldCache.address);
			MemoryUtil.memPutLong(p + 392, cacheUpdates.address);
			MemoryUtil.memPutInt(p + 400, ax);
			MemoryUtil.memPutInt(p + 404, ay);
			MemoryUtil.memPutInt(p + 408, az);
			MemoryUtil.memPutInt(p + 412, cacheEpoch);
		}

	}

	private static void putVec4(long p, float x, float y, float z, float w) {
		MemoryUtil.memPutFloat(p, x);
		MemoryUtil.memPutFloat(p + 4, y);
		MemoryUtil.memPutFloat(p + 8, z);
		MemoryUtil.memPutFloat(p + 12, w);
	}

	private void destroyPipelines(long[] handles) {
		for (long handle : handles) {
			if (handle != VK_NULL_HANDLE) vkDestroyPipeline(ctx.device, handle, null);
		}
	}

	private Buf stars;

	@Override
	public void close() {
		if (passTimers != null) passTimers.close();
		if (rr != null) rr.close();
		if (stars != null) stars.close();
		if (pipelines != null) destroyPipelines(pipelines);
		if (output != null) output.close();
		if (surfaces != null) surfaces.close();
		if (filteredDiffuse != null) filteredDiffuse.close();
		if (filteredSpecular != null) filteredSpecular.close();
		if (worldCache != null) worldCache.close();
		if (cacheUpdates != null) cacheUpdates.close();
		for (Buf b : history) if (b != null) b.close();
		for (Buf b : specularHistory) if (b != null) b.close();
		for (Buf b : dynamicLights) if (b != null) b.close();
		for (Buf b : ubo) if (b != null) b.close();
		acesLut.close();
		hdrLut.close();
		if (preciseOutput != null) preciseOutput.close();
		vkDestroySampler(ctx.device, sampler, null);
		vkDestroyDescriptorPool(ctx.device, descriptorPool, null);
		vkDestroyPipelineLayout(ctx.device, pipelineLayout, null);
		vkDestroyDescriptorSetLayout(ctx.device, setLayout, null);
	}
}
