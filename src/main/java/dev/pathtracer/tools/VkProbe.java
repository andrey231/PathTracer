package dev.pathtracer.tools;

import dev.pathtracer.core.RtRequirements;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.util.HashSet;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.*;

public final class VkProbe {
	public static void main(String[] args) {
		boolean anySuitable = false;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkApplicationInfo app = VkApplicationInfo.calloc(stack)
					.sType$Default()
					.pApplicationName(stack.UTF8("pathtracer-vkprobe"))
					.apiVersion(VK13.VK_API_VERSION_1_3);
			VkInstanceCreateInfo ci = VkInstanceCreateInfo.calloc(stack)
					.sType$Default()
					.pApplicationInfo(app);
			PointerBuffer pInstance = stack.mallocPointer(1);
			check(vkCreateInstance(ci, null, pInstance), "vkCreateInstance");
			VkInstance instance = new VkInstance(pInstance.get(0), ci);

			IntBuffer count = stack.mallocInt(1);
			vkEnumeratePhysicalDevices(instance, count, null);
			PointerBuffer devices = stack.mallocPointer(count.get(0));
			vkEnumeratePhysicalDevices(instance, count, devices);

			for (int i = 0; i < devices.capacity(); i++) {
				VkPhysicalDevice pd = new VkPhysicalDevice(devices.get(i), instance);
				VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.malloc(stack);
				vkGetPhysicalDeviceProperties(pd, props);
				Set<String> exts = deviceExtensions(pd);

				boolean nvidia = props.vendorID() == RtRequirements.NVIDIA_VENDOR_ID;
				boolean allRequired = exts.containsAll(RtRequirements.REQUIRED_DEVICE_EXTENSIONS);
				boolean suitable = nvidia && allRequired;
				anySuitable |= suitable;

				System.out.printf("%n[%d] %s  (vendor 0x%04X, Vulkan %d.%d.%d)%n", i, props.deviceNameString(),
						props.vendorID(), VK_API_VERSION_MAJOR(props.apiVersion()),
						VK_API_VERSION_MINOR(props.apiVersion()), VK_API_VERSION_PATCH(props.apiVersion()));
				for (String e : RtRequirements.REQUIRED_DEVICE_EXTENSIONS)
					System.out.printf("    required  %-45s %s%n", e, exts.contains(e) ? "yes" : "MISSING");
				for (String e : RtRequirements.OPTIONAL_DEVICE_EXTENSIONS)
					System.out.printf("    optional  %-45s %s%n", e, exts.contains(e) ? "yes" : "no");
				System.out.println("    => " + (suitable ? "SUITABLE" : nvidia ? "not suitable (missing extensions)" : "not suitable (not NVIDIA, req. P3)"));
			}
			vkDestroyInstance(instance, null);
		}
		System.out.println(anySuitable ? "\nOK: suitable RTX device found." : "\nFAIL: no suitable device.");
		System.exit(anySuitable ? 0 : 1);
	}

	private static Set<String> deviceExtensions(VkPhysicalDevice pd) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			IntBuffer n = stack.mallocInt(1);
			vkEnumerateDeviceExtensionProperties(pd, (String) null, n, null);

			try (VkExtensionProperties.Buffer buf = VkExtensionProperties.malloc(n.get(0))) {
				vkEnumerateDeviceExtensionProperties(pd, (String) null, n, buf);
				Set<String> out = new HashSet<>();
				for (VkExtensionProperties p : buf) out.add(p.extensionNameString());
				return out;
			}
		}
	}

	private static void check(int res, String what) {
		if (res != VK_SUCCESS) throw new IllegalStateException(what + " failed: " + res);
	}
}
