package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;

import static dev.pathtracer.core.render.TraceLayout.RR_CACHE_MISSES;
import static org.lwjgl.vulkan.VK13.*;

final class TracePipelines implements AutoCloseable {
	private static final int PASS_COUNT = RR_CACHE_MISSES + 1;
	private static final int LOCAL_SIZE = 8;
	private final VkCtx ctx;
	private final FrameRing ring;
	private final long layout;
	private long[] pipelines;
	private long[] prepared;
	private volatile int completedPasses;

	TracePipelines(VkCtx ctx, FrameRing ring, long layout) {
		this.ctx = ctx;
		this.ring = ring;
		this.layout = layout;
	}

	boolean ready() {
		return pipelines != null;
	}

	float progress() {
		return (float) completedPasses / PASS_COUNT;
	}

	void prepare(ByteBuffer spirv) {
		completedPasses = 0;
		long[] replacement = new long[PASS_COUNT];

		try (MemoryStack stack = MemoryStack.stackPush()) {
			var handle = stack.mallocLong(1);
			var info = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv);
			Vk.check(vkCreateShaderModule(ctx.device, info, null, handle), "shader module");
			long module = handle.get(0);

			try {
				build(stack, module, replacement);
			} catch (RuntimeException | Error failure) {
				destroy(replacement);
				throw failure;
			} finally {
				vkDestroyShaderModule(ctx.device, module, null);
			}
		}

		prepared = replacement;
	}

	void publish() {
		long[] old = pipelines;
		if (old != null) ring.retire(() -> destroy(old));
		pipelines = prepared;
		prepared = null;
	}

	private void build(MemoryStack stack, long module, long[] replacement) {
		var passValue = stack.malloc(Integer.BYTES);
		var entry = VkSpecializationMapEntry.calloc(1, stack).constantID(0).offset(0).size(Integer.BYTES);
		var specialization = VkSpecializationInfo.calloc(stack).pMapEntries(entry).pData(passValue);
		var info = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(layout);
		info.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module)
				.pName(stack.UTF8("main")).pSpecializationInfo(specialization);
		var handle = stack.mallocLong(1);

		for (int pass = 0; pass < PASS_COUNT; pass++) {
			passValue.putInt(0, pass);
			handle.put(0, VK_NULL_HANDLE);
			int result = vkCreateComputePipelines(ctx.device, VK_NULL_HANDLE, info, null, handle);
			replacement[pass] = handle.get(0);
			Vk.check(result, "vkCreateComputePipelines");
			completedPasses = pass + 1;
		}
	}

	void dispatch(VkCommandBuffer cb, int pass, int w, int h) {
		vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines[pass]);
		vkCmdDispatch(cb, (w + LOCAL_SIZE - 1) / LOCAL_SIZE, (h + LOCAL_SIZE - 1) / LOCAL_SIZE, 1);
	}

	private void destroy(long[] handles) {
		for (long handle : handles) {
			if (handle != VK_NULL_HANDLE) vkDestroyPipeline(ctx.device, handle, null);
		}
	}

	@Override
	public void close() {
		if (prepared != null) destroy(prepared);
		if (pipelines != null) destroy(pipelines);
	}
}
