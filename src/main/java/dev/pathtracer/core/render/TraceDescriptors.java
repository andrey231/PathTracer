package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Img;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import it.unimi.dsi.fastutil.longs.LongList;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.util.LinkedHashMap;

import static dev.pathtracer.core.render.TraceBinding.*;
import static org.lwjgl.vulkan.VK13.*;

final class TraceDescriptors implements AutoCloseable {
	private static final TraceBinding[] BINDINGS = TraceBinding.values();
	private static final TraceBinding[] RR = {
			RR_COLOR, RR_DIFFUSE, RR_SPECULAR, RR_NORMALS, RR_DEPTH, RR_MOTION, RR_SPECULAR_DISTANCE, RR_OUTPUT
	};

	private final VkCtx ctx;
	private final long[] sets = new long[FrameRing.SLOTS];
	private final Buf[] buffers = new Buf[FrameRing.SLOTS];
	private final FrameUniforms[] uniforms = new FrameUniforms[FrameRing.SLOTS];
	private final VkDescriptorImageInfo.Buffer textureInfos = VkDescriptorImageInfo.calloc(TEXTURES.count);
	private long setLayout;
	private long pipelineLayout;
	private long pool;
	private long sampler;

	TraceDescriptors(VkCtx ctx) {
		this.ctx = ctx;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			createLayouts(stack);
			allocateSets(stack);
			createSampler(stack);
		} catch (RuntimeException | Error failure) {
			close();
			throw failure;
		}
	}

	long pipelineLayout() {
		return pipelineLayout;
	}

	FrameUniforms uniforms(int slot) {
		return uniforms[slot];
	}

	private void createLayouts(MemoryStack stack) {
		var bindings = VkDescriptorSetLayoutBinding.calloc(BINDINGS.length, stack);
		var bindingFlags = stack.callocInt(BINDINGS.length);

		for (int i = 0; i < BINDINGS.length; i++) {
			TraceBinding b = BINDINGS[i];
			bindings.get(i).binding(b.binding).descriptorType(b.type).descriptorCount(b.count).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			if (b.partiallyBound) bindingFlags.put(i, VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT);
		}

		var flags = VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack).sType$Default().pBindingFlags(bindingFlags);
		var setInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pNext(flags).pBindings(bindings);
		var handle = stack.mallocLong(1);
		Vk.check(vkCreateDescriptorSetLayout(ctx.device, setInfo, null, handle), "set layout");
		setLayout = handle.get(0);

		var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout));
		Vk.check(vkCreatePipelineLayout(ctx.device, layoutInfo, null, handle), "pipeline layout");
		pipelineLayout = handle.get(0);
	}

	private void allocateSets(MemoryStack stack) {
		var counts = new LinkedHashMap<Integer, Integer>();

		for (TraceBinding b : BINDINGS) {
			counts.merge(b.type, b.count * FrameRing.SLOTS, Integer::sum);
		}

		var sizes = VkDescriptorPoolSize.calloc(counts.size(), stack);
		int index = 0;

		for (var entry : counts.entrySet()) {
			sizes.get(index++).type(entry.getKey()).descriptorCount(entry.getValue());
		}

		var poolInfo = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(FrameRing.SLOTS).pPoolSizes(sizes);
		var handle = stack.mallocLong(1);
		Vk.check(vkCreateDescriptorPool(ctx.device, poolInfo, null, handle), "descriptor pool");
		pool = handle.get(0);
		var layouts = stack.mallocLong(FrameRing.SLOTS);

		for (int i = 0; i < FrameRing.SLOTS; i++) {
			layouts.put(i, setLayout);
		}

		var allocation = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool).pSetLayouts(layouts);
		var handles = stack.mallocLong(FrameRing.SLOTS);
		Vk.check(vkAllocateDescriptorSets(ctx.device, allocation, handles), "descriptor sets");

		for (int i = 0; i < FrameRing.SLOTS; i++) {
			sets[i] = handles.get(i);
			buffers[i] = Buf.dynamic(ctx, FrameUniforms.BYTES, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
			uniforms[i] = new FrameUniforms(buffers[i].mapped);
		}
	}

	private void createSampler(MemoryStack stack) {
		var handle = stack.mallocLong(1);
		var info = VkSamplerCreateInfo.calloc(stack).sType$Default()
				.magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
				.mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR)
				.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(VK_LOD_CLAMP_NONE);
		Vk.check(vkCreateSampler(ctx.device, info, null, handle), "sampler");
		sampler = handle.get(0);
	}

	private static VkWriteDescriptorSet write(VkWriteDescriptorSet.Buffer writes, long set, TraceBinding binding) {
		return writes.get().sType$Default().dstSet(set).dstBinding(binding.binding).descriptorCount(1).descriptorType(binding.type);
	}

	private static void image(MemoryStack stack, VkWriteDescriptorSet.Buffer writes, long set, TraceBinding binding, long view, long sampler) {
		var info = VkDescriptorImageInfo.calloc(1, stack).sampler(sampler).imageView(view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
		write(writes, set, binding).pImageInfo(info);
	}

	void update(int slot, long tlas, FrameParams frame, LongList textures, Img output, Img preciseOutput,
			AcesLut aces, AcesLut hdr, NgxRayReconstruction rr) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long set = sets[slot];
			var writes = VkWriteDescriptorSet.calloc(BINDINGS.length, stack);
			var scene = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).sType$Default().pAccelerationStructures(stack.longs(tlas));
			write(writes, set, SCENE).pNext(scene);
			image(stack, writes, set, OUTPUT, output.view, VK_NULL_HANDLE);
			image(stack, writes, set, ALBEDO, frame.albedoView, sampler);
			image(stack, writes, set, NORMAL, frame.normalView, sampler);
			image(stack, writes, set, SPECULAR, frame.specularView, sampler);
			write(writes, set, FRAME).pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(buffers[slot].handle).range(FrameUniforms.BYTES));
			image(stack, writes, set, CLOUDS, frame.cloudView, sampler);
			image(stack, writes, set, CAUSTICS, frame.causticsView, sampler);

			int count = Math.min(textures.size(), TEXTURES.count);

			if (count > 0) {
				textureInfos.limit(count);

				for (int i = 0; i < count; i++) {
					textureInfos.get(i).sampler(sampler).imageView(textures.getLong(i)).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
				}

				write(writes, set, TEXTURES).descriptorCount(count).pImageInfo(textureInfos);
			}

			image(stack, writes, set, ACES_LUT, aces.view(), aces.sampler);
			image(stack, writes, set, HDR_LUT, hdr.view(), hdr.sampler);
			image(stack, writes, set, PRECISE_OUTPUT, preciseOutput.view, VK_NULL_HANDLE);

			if (rr != null) {
				for (int i = 0; i < RR.length; i++) {
					image(stack, writes, set, RR[i], rr.textures[i].view, VK_NULL_HANDLE);
				}
			}

			writes.flip();
			vkUpdateDescriptorSets(ctx.device, writes, null);
		}
	}

	void bind(VkCommandBuffer cb, MemoryStack stack, int slot) {
		vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(sets[slot]), null);
	}

	@Override
	public void close() {
		vkDestroyDescriptorPool(ctx.device, pool, null);
		vkDestroySampler(ctx.device, sampler, null);
		vkDestroyPipelineLayout(ctx.device, pipelineLayout, null);
		vkDestroyDescriptorSetLayout(ctx.device, setLayout, null);

		for (Buf buffer : buffers) {
			if (buffer != null) buffer.close();
		}

		textureInfos.free();
	}
}
