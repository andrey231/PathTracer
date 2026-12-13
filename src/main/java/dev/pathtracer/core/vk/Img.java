package dev.pathtracer.core.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;

import static org.lwjgl.util.vma.Vma.*;
import static org.lwjgl.vulkan.KHRSynchronization2.vkCmdPipelineBarrier2KHR;
import static org.lwjgl.vulkan.VK13.*;

public final class Img implements AutoCloseable {
	private final VkCtx ctx;
	public final long image;
	public final long allocation;
	public final long view;
	public final int width, height, format;

	public Img(VkCtx ctx, int width, int height, int format, int usage) {
		this(ctx, width, height, 1, format, usage);
	}

	public Img(VkCtx ctx, int width, int height, int depth, int format, int usage) {
		this.ctx = ctx;
		this.width = width;
		this.height = height;
		this.format = format;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkImageCreateInfo ici = VkImageCreateInfo.calloc(stack).sType$Default()
					.imageType(depth == 1 ? VK_IMAGE_TYPE_2D : VK_IMAGE_TYPE_3D)
					.format(format)
					.extent(e -> e.set(width, height, depth))
					.mipLevels(1).arrayLayers(1)
					.samples(VK_SAMPLE_COUNT_1_BIT)
					.tiling(VK_IMAGE_TILING_OPTIMAL)
					.usage(usage)
					.sharingMode(VK_SHARING_MODE_EXCLUSIVE)
					.initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
			VmaAllocationCreateInfo aci = VmaAllocationCreateInfo.calloc(stack).usage(VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
			LongBuffer p = stack.mallocLong(1);
			PointerBuffer pa = stack.mallocPointer(1);
			Vk.check(vmaCreateImage(ctx.vma, ici, aci, p, pa, null), "vmaCreateImage");
			this.image = p.get(0);
			this.allocation = pa.get(0);
			VkImageViewCreateInfo vci = VkImageViewCreateInfo.calloc(stack).sType$Default()
					.image(image).viewType(depth == 1 ? VK_IMAGE_VIEW_TYPE_2D : VK_IMAGE_VIEW_TYPE_3D).format(format)
					.subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
			Vk.check(vkCreateImageView(ctx.device, vci, null, p), "vkCreateImageView");
			this.view = p.get(0);
		}
	}

	public void toGeneral(VkCommandBuffer cb) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkImageMemoryBarrier2.Buffer b = VkImageMemoryBarrier2.calloc(1, stack).sType$Default()
					.srcStageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT).srcAccessMask(0)
					.dstStageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT)
					.dstAccessMask(VK_ACCESS_2_MEMORY_READ_BIT | VK_ACCESS_2_MEMORY_WRITE_BIT)
					.oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
					.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
					.image(image)
					.subresourceRange(r -> r.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1));
			vkCmdPipelineBarrier2KHR(cb, VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(b));
		}
	}

	@Override
	public void close() {
		vkDestroyImageView(ctx.device, view, null);
		vmaDestroyImage(ctx.vma, image, allocation);
	}
}
