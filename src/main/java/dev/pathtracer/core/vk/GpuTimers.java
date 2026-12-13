package dev.pathtracer.core.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.KHRSynchronization2.vkCmdWriteTimestamp2KHR;
import static org.lwjgl.vulkan.VK13.*;

public final class GpuTimers implements AutoCloseable {
	private final VkCtx ctx;
	private final long pool;
	private final int marks;
	private final double nsPerTick;
	private final boolean[] written = new boolean[FrameRing.SLOTS];
	private final double[] smoothedMs;

	public GpuTimers(VkCtx ctx, int marks) {
		this.ctx = ctx;
		this.marks = marks;
		this.smoothedMs = new double[marks - 1];
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.malloc(stack);
			vkGetPhysicalDeviceProperties(ctx.physicalDevice, props);
			nsPerTick = props.limits().timestampPeriod();
			LongBuffer p = stack.mallocLong(1);
			Vk.check(vkCreateQueryPool(ctx.device, VkQueryPoolCreateInfo.calloc(stack).sType$Default()
					.queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(marks * FrameRing.SLOTS), null, p), "vkCreateQueryPool");
			pool = p.get(0);
		}
	}

	public void beginSlot(VkCommandBuffer cb, int slot) {
		if (written[slot]) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				LongBuffer ts = stack.mallocLong(marks);
				int res = vkGetQueryPoolResults(ctx.device, pool, slot * marks, marks, ts, 8, VK_QUERY_RESULT_64_BIT);
				if (res == VK_SUCCESS) {
					for (int i = 0; i + 1 < marks; i++) {
						double ms = (ts.get(i + 1) - ts.get(i)) * nsPerTick / 1e6;
						smoothedMs[i] = smoothedMs[i] == 0 ? ms : smoothedMs[i] * 0.9 + ms * 0.1;
					}
				}
			}
		}
		vkCmdResetQueryPool(cb, pool, slot * marks, marks);
		written[slot] = false;
	}

	public void mark(VkCommandBuffer cb, int slot, int index) {
		vkCmdWriteTimestamp2KHR(cb, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, pool, slot * marks + index);
		if (index == marks - 1) written[slot] = true;
	}

	public double ms(int interval) {
		return smoothedMs[interval];
	}

	@Override
	public void close() {
		vkDestroyQueryPool(ctx.device, pool, null);
	}
}
