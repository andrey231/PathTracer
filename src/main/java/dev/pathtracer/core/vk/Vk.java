package dev.pathtracer.core.vk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;

import static org.lwjgl.vulkan.KHRSynchronization2.vkCmdPipelineBarrier2KHR;
import static org.lwjgl.vulkan.VK13.*;

public final class Vk {
	private Vk() {}

	public static void check(int result, String what) {
		if (result != VK_SUCCESS) throw new IllegalStateException(what + " failed: VkResult " + result);
	}

	public static long alignUp(long v, long a) {
		return (v + a - 1) / a * a;
	}

	public static void barrier(VkCommandBuffer cb, long srcStage, long srcAccess, long dstStage, long dstAccess) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkMemoryBarrier2.Buffer b = VkMemoryBarrier2.calloc(1, stack).sType$Default()
					.srcStageMask(srcStage).srcAccessMask(srcAccess)
					.dstStageMask(dstStage).dstAccessMask(dstAccess);
			vkCmdPipelineBarrier2KHR(cb, VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(b));
		}
	}

	public static void fullBarrier(VkCommandBuffer cb) {
		barrier(cb, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT,
				VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT);
	}
}
