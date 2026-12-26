package dev.pathtracer.mc;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import dev.pathtracer.core.RtRequirements;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceOpacityMicromapFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDevicePipelineBinaryFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR;

import java.util.HashSet;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceProperties;

public final class RtFeatures {
	private RtFeatures() {}

	private static Set<String> withMemoryBudget() {
		Set<String> exts = new HashSet<>(RtRequirements.REQUIRED_DEVICE_EXTENSIONS);

		exts.add("VK_EXT_memory_budget");
		return exts;
	}

	private static final VulkanPNextStruct AS_FEATURES = new VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR.class);
	private static final VulkanPNextStruct RQ_FEATURES = new VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR.class);

	public static final FeatureSet PIPELINE_BINARIES = new FeatureSet("LuxelWave: pipeline binaries",
			Set.of("VK_KHR_pipeline_binary", "VK_KHR_maintenance5"),
			Set.of(new VulkanFeature(new VulkanPNextStruct(VkPhysicalDevicePipelineBinaryFeaturesKHR.class), "pipelineBinaries")),
			device -> true);

	public static final FeatureSet OPACITY_MAPS = new FeatureSet("LuxelWave: opacity micromaps",
			Set.of("VK_EXT_opacity_micromap", "VK_KHR_acceleration_structure", "VK_KHR_deferred_host_operations"),
			Set.of(new VulkanFeature(new VulkanPNextStruct(VkPhysicalDeviceOpacityMicromapFeaturesEXT.class), "micromap")),
			device -> true);

	public static final FeatureSet REFLEX = new FeatureSet("LuxelWave: NVIDIA Reflex Low Latency",
			Set.of("VK_NV_low_latency2", "VK_KHR_present_id"), Set.of(), device -> true);

	public static final FeatureSet RAY_RECONSTRUCTION = new FeatureSet("LuxelWave: NGX Ray Reconstruction",
			Set.of("VK_NVX_binary_import", "VK_NVX_image_view_handle", "VK_KHR_buffer_device_address", "VK_KHR_push_descriptor"),
			Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"),
					new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageReadWithoutFormat"),
					new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageWriteWithoutFormat")), device -> {
				try (MemoryStack stack = MemoryStack.stackPush()) {
					VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.malloc(stack);
					vkGetPhysicalDeviceProperties(device, props);
					return props.vendorID() == RtRequirements.NVIDIA_VENDOR_ID;
				}
			});

	public static final FeatureSet RAY_TRACING = new FeatureSet(
			"LuxelWave: ray query",
			withMemoryBudget(),
			Set.of(
					new VulkanFeature(AS_FEATURES, "accelerationStructure"),
					new VulkanFeature(RQ_FEATURES, "rayQuery"),
					new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"),
					new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "scalarBlockLayout"),
					new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt64"),

					new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "runtimeDescriptorArray"),
					new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderSampledImageArrayNonUniformIndexing"),
					new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "descriptorBindingPartiallyBound")
			),
			device -> {

				try (MemoryStack stack = MemoryStack.stackPush()) {
					VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.malloc(stack);
					vkGetPhysicalDeviceProperties(device, props);
					return props.vendorID() == RtRequirements.NVIDIA_VENDOR_ID;
				}
			}
	);
}
