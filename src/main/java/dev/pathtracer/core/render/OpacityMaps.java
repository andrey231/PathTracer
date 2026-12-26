package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.core.world.SectionMeshData;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.EXTOpacityMicromap.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
import static org.lwjgl.vulkan.VK13.*;

final class OpacityMaps implements AutoCloseable {
	private final VkCtx ctx;
	private final FrameRing ring;
	private final CutoutAtlas atlas;
	private final Buf[] indices = new Buf[FrameRing.SLOTS];
	private Buf storage;
	private long handle;
	private long cursor;
	private boolean reported;

	OpacityMaps(VkCtx ctx, FrameRing ring, CutoutAtlas atlas) {
		this.ctx = ctx;
		this.ring = ring;
		this.atlas = atlas;
	}

	static boolean supported(VkCtx ctx) {
		if (!ctx.device.getCapabilities().VK_EXT_opacity_micromap) return false;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			var limits = VkPhysicalDeviceOpacityMicromapPropertiesEXT.calloc(stack).sType$Default();
			var properties = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(limits.address());
			vkGetPhysicalDeviceProperties2(ctx.physicalDevice, properties);
			return limits.maxOpacity2StateSubdivisionLevel() >= CutoutAtlas.LEVEL;
		}
	}

	private static VkMicromapUsageEXT.Buffer usage(MemoryStack stack, int count) {
		return VkMicromapUsageEXT.calloc(1, stack).format(VK_OPACITY_MICROMAP_FORMAT_2_STATE_EXT)
				.subdivisionLevel(CutoutAtlas.LEVEL).count(count);
	}

	void build(VkCommandBuffer cb) {
		int count = atlas.triangles.size();

		try (MemoryStack stack = MemoryStack.stackPush()) {
			var info = VkMicromapBuildInfoEXT.calloc(1, stack).sType$Default().type(VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT)
					.mode(VK_BUILD_MICROMAP_MODE_BUILD_EXT).usageCountsCount(1).pUsageCounts(usage(stack, count))
					.triangleArrayStride(VkMicromapTriangleEXT.SIZEOF);
			var sizes = VkMicromapBuildSizesInfoEXT.calloc(stack).sType$Default();
			vkGetMicromapBuildSizesEXT(ctx.device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info.get(0), sizes);
			storage = Buf.device(ctx, sizes.micromapSize(), VK_BUFFER_USAGE_MICROMAP_STORAGE_BIT_EXT);
			var create = VkMicromapCreateInfoEXT.calloc(stack).sType$Default().type(VK_MICROMAP_TYPE_OPACITY_MICROMAP_EXT)
					.buffer(storage.handle).size(storage.size);
			var result = stack.mallocLong(1);
			Vk.check(vkCreateMicromapEXT(ctx.device, create, null, result), "opacity micromap");
			handle = result.get(0);

			long dataBytes = Vk.alignUp((long) count * CutoutAtlas.BYTES, 256);
			long bytes = dataBytes + (long) count * VkMicromapTriangleEXT.SIZEOF;
			Buf input = Buf.dynamic(ctx, bytes + 256, VK_BUFFER_USAGE_MICROMAP_BUILD_INPUT_READ_ONLY_BIT_EXT);
			ring.retire(input);
			long start = Vk.alignUp(input.address, 256);
			long mapped = input.mapped + (start - input.address);
			var data = MemoryUtil.memByteBuffer(mapped, (int) dataBytes);
			var triangles = VkMicromapTriangleEXT.create(mapped + dataBytes, count);

			for (int i = 0; i < count; i++) {
				triangles.get(i).dataOffset(data.position()).subdivisionLevel((short) CutoutAtlas.LEVEL)
						.format((short) VK_OPACITY_MICROMAP_FORMAT_2_STATE_EXT);
				data.put(atlas.triangles.get(i));
			}

			int alignment = Math.max(256, ctx.asScratchAlignment);
			Buf scratch = Buf.device(ctx, sizes.buildScratchSize() + alignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			ring.retire(scratch);
			info.data().deviceAddress(start);
			info.triangleArray().deviceAddress(start + dataBytes);
			info.scratchData().deviceAddress(Vk.alignUp(scratch.address, alignment));
			info.dstMicromap(handle);
			vkCmdBuildMicromapsEXT(cb, info);
			Vk.barrier(cb, VK_PIPELINE_STAGE_2_MICROMAP_BUILD_BIT_EXT, VK_ACCESS_2_MICROMAP_WRITE_BIT_EXT,
					VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_2_MICROMAP_READ_BIT_EXT);
			atlas.triangles.clear();
			System.getLogger("pathtracer").log(System.Logger.Level.INFO, "OMM built " + count + " triangle maps, " + storage.size + " bytes");
		}
	}

	void begin(int slot, long bytes) {
		cursor = 0;
		if (bytes == 0 || indices[slot] != null && indices[slot].size >= bytes) return;
		Buf buffer = Buf.dynamic(ctx, Vk.alignUp(bytes, 65536), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR);
		ring.retire(indices[slot]);
		indices[slot] = buffer;
	}

	void index(int slot, SectionMeshData mesh, AccelManager.SectionGpu section) {
		int count = Math.min(mesh.translucentBase - mesh.cutoutBase, AccelManager.MAX_QUADS);
		if (count <= 0) return;
		long uv = MemoryUtil.memAddress(mesh.data) + (long) mesh.quadCount * SectionMeshData.POS_BYTES
				+ (long) mesh.cutoutBase * SectionMeshData.UV_BYTES;
		Buf buffer = indices[slot];
		section.opacityAddress = buffer.address + cursor;

		for (int i = 0; i < count; i++, uv += 16) {
			int index = atlas.lookup(MemoryUtil.memGetInt(uv), MemoryUtil.memGetInt(uv + 4),
					MemoryUtil.memGetInt(uv + 8), MemoryUtil.memGetInt(uv + 12));
			int unknown = VK_OPACITY_MICROMAP_SPECIAL_INDEX_FULLY_UNKNOWN_TRANSPARENT_EXT;
			MemoryUtil.memPutInt(buffer.mapped + cursor, index < 0 ? unknown : index);
			MemoryUtil.memPutInt(buffer.mapped + cursor + 4, index < 0 ? unknown : index + 1);
			cursor += 8;
			if (index >= 0) section.opacityCount += 2;
		}

		if (!reported && section.opacityCount > 0) {
			reported = true;
			System.getLogger("pathtracer").log(System.Logger.Level.INFO, "OMM first section, mapped triangles " + section.opacityCount);
		}
	}

	void attach(MemoryStack stack, VkAccelerationStructureGeometryTrianglesDataKHR triangles, AccelManager.SectionGpu section) {
		var opacity = VkAccelerationStructureTrianglesOpacityMicromapEXT.calloc(stack).sType$Default()
				.indexType(VK_INDEX_TYPE_UINT32).indexStride(4).micromap(handle)
				.usageCountsCount(1).pUsageCounts(usage(stack, section.opacityCount));
		opacity.indexBuffer().deviceAddress(section.opacityAddress);
		triangles.pNext(opacity.address());
	}

	@Override
	public void close() {
		for (Buf buffer : indices) {
			if (buffer != null) buffer.close();
		}

		if (handle != 0) vkDestroyMicromapEXT(ctx.device, handle, null);
		if (storage != null) storage.close();
	}
}
