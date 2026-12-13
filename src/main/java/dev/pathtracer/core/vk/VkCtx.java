package dev.pathtracer.core.vk;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.util.vma.VmaVulkanFunctions;
import org.lwjgl.vulkan.*;

import static org.lwjgl.util.vma.Vma.*;
import static org.lwjgl.vulkan.VK12.*;

public final class VkCtx implements AutoCloseable {
	public final VkDevice device;
	public final VkPhysicalDevice physicalDevice;
	public final VkQueue queue;
	public final int queueFamily;
	public final long vma;
	public final int asScratchAlignment;
	public final String deviceName;

	public VkCtx(VkDevice device, VkQueue queue, int queueFamily) {
		this.device = device;
		this.physicalDevice = device.getPhysicalDevice();
		this.queue = queue;
		this.queueFamily = queueFamily;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VmaVulkanFunctions fns = VmaVulkanFunctions.calloc(stack).set(physicalDevice.getInstance(), device);
			VmaAllocatorCreateInfo ci = VmaAllocatorCreateInfo.calloc(stack)
					.flags(VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT
							| (device.getCapabilities().VK_EXT_memory_budget ? VMA_ALLOCATOR_CREATE_EXT_MEMORY_BUDGET_BIT : 0))
					.instance(physicalDevice.getInstance())
					.physicalDevice(physicalDevice)
					.device(device)
					.vulkanApiVersion(VK_API_VERSION_1_2)
					.pVulkanFunctions(fns);
			PointerBuffer p = stack.mallocPointer(1);
			Vk.check(vmaCreateAllocator(ci, p), "vmaCreateAllocator");
			this.vma = p.get(0);

			VkPhysicalDeviceAccelerationStructurePropertiesKHR asProps = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType$Default();
			VkPhysicalDeviceProperties2 props = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(asProps);
			vkGetPhysicalDeviceProperties2(physicalDevice, props);
			this.asScratchAlignment = Math.max(1, asProps.minAccelerationStructureScratchOffsetAlignment());
			this.deviceName = props.properties().deviceNameString();
		}
	}

	@Override
	public void close() {
		vmaDestroyAllocator(vma);
	}
}
