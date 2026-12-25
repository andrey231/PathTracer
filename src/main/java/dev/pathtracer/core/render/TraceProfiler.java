package dev.pathtracer.core.render;

import com.google.gson.JsonObject;
import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.GpuTimers;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Arrays;
import java.util.Locale;

import static org.lwjgl.util.vma.Vma.vmaInvalidateAllocation;
import static org.lwjgl.vulkan.VK13.*;

final class TraceProfiler implements AutoCloseable {
	enum Pass {
		PRIMARY, DIFFUSE_OR_RR_INPUTS, SPECULAR_OR_RR_EVALUATE, SPATIAL_FILTER, RESOLVE, CACHE_UPDATE, COPY
	}

	enum CachePass {
		TRAIN, MERGE, INPUT, MISSES
	}

	private static final Pass[] PASSES = Pass.values();
	private static final CachePass[] CACHE_PASSES = CachePass.values();
	private final VkCtx ctx;
	private final GpuTimers passTimers;
	private final GpuTimers cacheTimers;
	private final Buf[] queueCounts = new Buf[FrameRing.SLOTS];
	private final int[] queueSizes = new int[FrameRing.SLOTS];
	private double queueFraction = -1;

	TraceProfiler(VkCtx ctx) {
		this.ctx = ctx;

		if (!Boolean.getBoolean("pathtracer.profilePasses")) {
			passTimers = null;
			cacheTimers = null;
			return;
		}

		passTimers = new GpuTimers(ctx, PASSES.length + 1);

		try {
			cacheTimers = new GpuTimers(ctx, CACHE_PASSES.length + 1);
		} catch (RuntimeException | Error failure) {
			passTimers.close();
			throw failure;
		}
	}

	boolean enabled() {
		return passTimers != null;
	}

	double queueFraction() {
		return queueFraction;
	}

	void addTimings(JsonObject timings) {
		if (!enabled()) return;

		for (Pass pass : PASSES) {
			timings.addProperty(pass.name().toLowerCase(Locale.ROOT), passTimers.ms(pass.ordinal()));
		}

		if (queueFraction < 0) return;

		for (CachePass pass : CACHE_PASSES) {
			timings.addProperty("rr_" + pass.name().toLowerCase(Locale.ROOT), cacheTimers.ms(pass.ordinal()));
		}
	}

	void beginFrame(VkCommandBuffer cb, int slot) {
		if (!enabled()) return;

		passTimers.beginSlot(cb, slot);
		passTimers.mark(cb, slot, 0);
	}

	void endPass(VkCommandBuffer cb, int slot, Pass pass) {
		if (enabled()) passTimers.mark(cb, slot, pass.ordinal() + 1);
	}

	void skipIndirect(VkCommandBuffer cb, int slot) {
		if (!enabled()) return;

		for (int i = Pass.DIFFUSE_OR_RR_INPUTS.ordinal(); i < Pass.COPY.ordinal(); i++) {
			endPass(cb, slot, PASSES[i]);
		}
	}

	void beginCache(VkCommandBuffer cb, int slot) {
		if (!enabled()) return;

		cacheTimers.beginSlot(cb, slot);
		cacheTimers.mark(cb, slot, 0);
	}

	void endCachePass(VkCommandBuffer cb, int slot, CachePass pass) {
		if (enabled()) cacheTimers.mark(cb, slot, pass.ordinal() + 1);
	}

	void finishFrame(VkCommandBuffer cb, MemoryStack stack, int slot, long queue, int pixels) {
		if (!enabled()) return;

		endPass(cb, slot, Pass.COPY);

		if (queue == VK_NULL_HANDLE) {
			queueFraction = -1;
			Arrays.fill(queueSizes, 0);
			return;
		}

		sampleQueue(cb, stack, slot, queue, pixels);
	}

	private void sampleQueue(VkCommandBuffer cb, MemoryStack stack, int slot, long queue, int pixels) {
		if (queueCounts[slot] == null) {
			queueCounts[slot] = Buf.readback(ctx, Integer.BYTES);
		}

		Buf count = queueCounts[slot];

		if (queueSizes[slot] > 0) {
			vmaInvalidateAllocation(ctx.vma, count.allocation, 0, VK_WHOLE_SIZE);
			queueFraction = (double) MemoryUtil.memGetInt(count.mapped) / queueSizes[slot];
		}

		queueSizes[slot] = pixels;
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_SHADER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_READ_BIT);
		VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack).size(Integer.BYTES);
		vkCmdCopyBuffer(cb, queue, count.handle, region);
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_HOST_BIT, VK_ACCESS_2_HOST_READ_BIT);
	}

	@Override
	public void close() {
		if (!enabled()) return;

		passTimers.close();
		cacheTimers.close();

		for (Buf count : queueCounts) {
			if (count != null) count.close();
		}
	}
}
