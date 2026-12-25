package dev.pathtracer.core.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;

import java.nio.LongBuffer;

import static org.lwjgl.util.vma.Vma.*;
import static org.lwjgl.vulkan.VK12.*;

public final class Buf implements AutoCloseable {
	private final VkCtx ctx;
	public final long handle;
	public final long allocation;
	public final long size;
	public final long address;

	public final long mapped;

	private Buf(VkCtx ctx, long handle, long allocation, long size, long address, long mapped) {
		this.ctx = ctx;
		this.handle = handle;
		this.allocation = allocation;
		this.size = size;
		this.address = address;
		this.mapped = mapped;
	}

	public static Buf device(VkCtx ctx, long size, int usage) {
		return create(ctx, size, usage, 0, VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
	}

	public static Buf readback(VkCtx ctx, long size) {
		return create(ctx, size, VK_BUFFER_USAGE_TRANSFER_DST_BIT,
				VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT | VMA_ALLOCATION_CREATE_MAPPED_BIT, VMA_MEMORY_USAGE_AUTO_PREFER_HOST);
	}

	public static Buf staging(VkCtx ctx, long size) {
		return create(ctx, size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
				VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT | VMA_ALLOCATION_CREATE_MAPPED_BIT, VMA_MEMORY_USAGE_AUTO_PREFER_HOST);
	}

	public static Buf dynamic(VkCtx ctx, long size, int usage) {
		return create(ctx, size, usage,
				VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT | VMA_ALLOCATION_CREATE_MAPPED_BIT, VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
	}

	private static Buf create(VkCtx ctx, long size, int usage, int vmaFlags, int vmaUsage) {
		size = Math.max(size, 16);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack).sType$Default()
					.size(size)
					.usage(usage | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
					.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
			VmaAllocationCreateInfo aci = VmaAllocationCreateInfo.calloc(stack).usage(vmaUsage).flags(vmaFlags);
			LongBuffer pBuf = stack.mallocLong(1);
			PointerBuffer pAlloc = stack.mallocPointer(1);
			VmaAllocationInfo info = VmaAllocationInfo.calloc(stack);
			Vk.check(vmaCreateBuffer(ctx.vma, bci, aci, pBuf, pAlloc, info), "vmaCreateBuffer(" + size + ")");
			long handle = pBuf.get(0);
			long address = vkGetBufferDeviceAddress(ctx.device, VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(handle));
			return new Buf(ctx, handle, pAlloc.get(0), size, address, info.pMappedData());
		}
	}

	@Override
	public void close() {
		vmaDestroyBuffer(ctx.vma, handle, allocation);
	}
}
