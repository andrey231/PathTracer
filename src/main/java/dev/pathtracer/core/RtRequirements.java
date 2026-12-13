package dev.pathtracer.core;

import java.util.List;

public final class RtRequirements {
	private RtRequirements() {}

	public static final int NVIDIA_VENDOR_ID = 0x10DE;

	public static final List<String> REQUIRED_DEVICE_EXTENSIONS = List.of(
			"VK_KHR_acceleration_structure",
			"VK_KHR_ray_query",
			"VK_KHR_deferred_host_operations"
	);

	public static final List<String> OPTIONAL_DEVICE_EXTENSIONS = List.of(
			"VK_NV_partitioned_acceleration_structure",
			"VK_NV_cluster_acceleration_structure",
			"VK_EXT_opacity_micromap",
			"VK_KHR_ray_tracing_position_fetch"
	);
}
