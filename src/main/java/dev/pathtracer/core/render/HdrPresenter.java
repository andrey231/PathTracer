package dev.pathtracer.core.render;

import dev.pathtracer.core.shader.ShaderCompiler;
import dev.pathtracer.core.vk.Img;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.mc.pack.ShaderPack;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.io.UncheckedIOException;

import static org.lwjgl.vulkan.VK13.*;
import static com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder.MAX_SUBMITS_IN_FLIGHT;

public final class HdrPresenter implements AutoCloseable {
	private final VkCtx ctx;
	private final long layout, pool, pipelineLayout, pipeline, sampler;
	private final long[] sets = new long[MAX_SUBMITS_IN_FLIGHT];
	private final Img[] images = new Img[MAX_SUBMITS_IN_FLIGHT];

	public HdrPresenter(VkCtx ctx) {
		this.ctx = ctx;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var bindings = VkDescriptorSetLayoutBinding.calloc(4, stack);
			for (int i = 0; i < bindings.capacity(); i++) {
				bindings.get(i).binding(i).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
						.descriptorType(i == 3 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			}
			var ptr = stack.mallocLong(1);
			Vk.check(vkCreateDescriptorSetLayout(ctx.device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
					.pBindings(bindings), null, ptr), "HDR descriptor layout");
			layout = ptr.get(0);
			var ranges = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(20);
			Vk.check(vkCreatePipelineLayout(ctx.device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
					.pSetLayouts(stack.longs(layout)).pPushConstantRanges(ranges), null, ptr), "HDR pipeline layout");
			pipelineLayout = ptr.get(0);
			var sizes = VkDescriptorPoolSize.calloc(2, stack);
			sizes.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(3 * sets.length);
			sizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(sets.length);
			Vk.check(vkCreateDescriptorPool(ctx.device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
					.maxSets(sets.length).pPoolSizes(sizes), null, ptr), "HDR descriptor pool");
			pool = ptr.get(0);
			var descriptors = stack.mallocLong(sets.length);
			var layouts = stack.mallocLong(sets.length);
			for (int i = 0; i < sets.length; i++) layouts.put(i, layout);
			Vk.check(vkAllocateDescriptorSets(ctx.device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
					.descriptorPool(pool).pSetLayouts(layouts), descriptors), "HDR descriptors");
			descriptors.get(sets);
			Vk.check(vkCreateSampler(ctx.device, VkSamplerCreateInfo.calloc(stack).sType$Default(), null, ptr), "HDR sampler");
			sampler = ptr.get(0);

			String filename = "/assets/pathtracer/shaders/core/hdr_present.comp";
			var code = ShaderCompiler.compileCompute(ShaderPack.classpath(filename), filename, name -> null, java.util.Map.of());
			try {
				Vk.check(vkCreateShaderModule(ctx.device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code),
						null, ptr), "HDR shader module");
				long module = ptr.get(0);
				try {
					var info = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(pipelineLayout);
					info.stage().sType$Default().module(module).stage(VK_SHADER_STAGE_COMPUTE_BIT).pName(stack.UTF8("main"));
					Vk.check(vkCreateComputePipelines(ctx.device, VK_NULL_HANDLE, info, null, ptr), "HDR compute pipeline");
					pipeline = ptr.get(0);
				} finally {
					vkDestroyShaderModule(ctx.device, module, null);
				}
			} finally {
				MemoryUtil.memFree(code);
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public long record(VkCommandBuffer cb, long submit, long gameView, int w, int h,
			TraceRenderer.PresentationWorld world, float sdrWhite, float hdrPeak, int colorMode, int vignetteTint) {
		int slot = (int) (submit % sets.length);
		Img output = images[slot];
		Vk.fullBarrier(cb);
		if (output == null || output.width != w || output.height != h) {
			Img replacement = new Img(ctx, w, h, VK_FORMAT_R16G16B16A16_SFLOAT,
					VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
			if (output != null) output.close();
			images[slot] = output = replacement;
			output.toGeneral(cb);
		}
		boolean useWorld = world != null && world.width() == w && world.height() == h;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var infos = VkDescriptorImageInfo.calloc(4, stack);
			infos.get(0).imageView(gameView).sampler(sampler).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
			infos.get(1).imageView(useWorld ? world.sdrView() : gameView).sampler(sampler).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
			infos.get(2).imageView(useWorld ? world.preciseView() : gameView).sampler(sampler).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
			infos.get(3).imageView(output.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
			var writes = VkWriteDescriptorSet.calloc(infos.capacity(), stack);
			for (int i = 0; i < writes.capacity(); i++) {
				var image = VkDescriptorImageInfo.create(infos.address(i), 1);
				writes.get(i).sType$Default().dstSet(sets[slot]).dstBinding(i).descriptorCount(1).pImageInfo(image)
						.descriptorType(i == 3 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
			}
			vkUpdateDescriptorSets(ctx.device, writes, null);
			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
			vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(sets[slot]), null);
			vkCmdPushConstants(cb, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
					stack.malloc(20).putInt(0, useWorld ? 1 : 0).putFloat(4, sdrWhite).putFloat(8, hdrPeak)
							.putInt(12, colorMode).putInt(16, vignetteTint));
			vkCmdDispatch(cb, (w + 7) / 8, (h + 7) / 8, 1);
		}
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_BLIT_BIT, VK_ACCESS_2_TRANSFER_READ_BIT);
		return output.image;
	}

	public void releaseImages() {
		for (int i = 0; i < images.length; i++) {
			if (images[i] != null) images[i].close();
			images[i] = null;
		}
	}

	@Override
	public void close() {
		releaseImages();
		vkDestroyPipeline(ctx.device, pipeline, null);
		vkDestroySampler(ctx.device, sampler, null);
		vkDestroyDescriptorPool(ctx.device, pool, null);
		vkDestroyPipelineLayout(ctx.device, pipelineLayout, null);
		vkDestroyDescriptorSetLayout(ctx.device, layout, null);
		ctx.close();
	}
}
