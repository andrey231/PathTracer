package dev.pathtracer.core.render;

import dev.pathtracer.core.CpuProfile;
import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.Vk;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.core.world.SectionMeshData;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.EXTOpacityMicromap.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.KHRSynchronization2.*;
import static org.lwjgl.vulkan.VK13.*;

public final class AccelManager implements AutoCloseable {

	public static final int MAX_QUADS = 1 << 18;

	public static final int MASK_TERRAIN = 0x01, MASK_CASTERS = 0x02, MASK_NON_CASTERS = 0x04, MASK_FIRST_PERSON_PLAYER = 0x08;
	public static final int SECTION_ENTRY_BYTES = 24;

	private static final int OMM_RANGE = Math.max(0, Integer.getInteger("luxelwave.ommRange", 32));
	private static final double BLAS_BUDGET_MS = 2.0;
	private static final int BLAS_MAX_PER_FRAME = 96;
	private static final int COMPACTION_BACKLOG_LIMIT = 1024;
	private static final long COMPACTION_BUDGET_NANOS = 650_000L;
	private static final long UPLOAD_BYTES_PER_FRAME = 8L << 20;
	private static final boolean COMPACT = !String.valueOf(System.getenv("PATHTRACER_DEBUG")).contains("nocompact");
	private static final int SECTION_BUILD_FLAGS = VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR
			| (COMPACT ? VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR : 0);
	private int batchLimit = 16;
	private final long[] compactQueries = new long[FrameRing.SLOTS];
	private final List<List<SectionGpu>> queriedSections = new ArrayList<>(FrameRing.SLOTS);
	private record CompactCandidate(SectionGpu section, long size) {}
	private final ArrayDeque<CompactCandidate> compactReady = new ArrayDeque<>();

	private final VkCtx ctx;
	private final FrameRing ring;
	private final Buf indexBuffer;
	private OpacityMaps opacity;
	private CutoutAtlas pendingAtlas;
	private int cameraX, cameraY, cameraZ;

	public boolean supportsOpacityMaps() {
		return OpacityMaps.supported(ctx);
	}

	public void setCutouts(CutoutAtlas atlas) {
		pendingAtlas = atlas;
	}

	public void updateCamera(double x, double y, double z) {
		if (opacity == null || OMM_RANGE == 0) return;
		int cx = (int) Math.floor(x / 8) * 8 + 4;
		int cy = (int) Math.floor(y / 8) * 8 + 4;
		int cz = (int) Math.floor(z / 8) * 8 + 4;
		if (cameraX == cx && cameraY == cy && cameraZ == cz) return;

		for (SectionGpu section : live) {
			if (section.opacityCount == 0) continue;
			if (section.nearCamera(cameraX, cameraY, cameraZ) != section.nearCamera(cx, cy, cz)) {
				markDirty(section.liveIndex);
			}
		}

		cameraX = cx;
		cameraY = cy;
		cameraZ = cz;
		version++;
	}

	private void refreshOpacity(VkCommandBuffer cb) {
		if (pendingAtlas == null) return;
		ring.retire(opacity);
		opacity = null;
		CutoutAtlas atlas = pendingAtlas;
		pendingAtlas = null;
		if (atlas.triangles.isEmpty()) return;
		OpacityMaps next = new OpacityMaps(ctx, ring, atlas);

		try {
			next.build(cb);
			opacity = next;
		} catch (RuntimeException failure) {
			ring.retire(next);
			System.getLogger("pathtracer").log(System.Logger.Level.WARNING, "OMM unavailable, using shader alpha tests", failure);
		}
	}
	private final Buf[] sectionStaging = new Buf[FrameRing.SLOTS];
	private final Buf[] sectionScratch = new Buf[FrameRing.SLOTS];

	public Buf indexBuffer() {
		return indexBuffer;
	}

	public static final class SectionGpu {
		public final long key;
		public final int sx, sy, sz;
		final int quadCount, cutoutBase, translucentBase, surfaceRevision;
		final Buf data;
		Buf blasBuffer;
		long blas;
		long blasAddress;
		long opacityAddress;
		int opacityCount;
		long compactedBytesSaved;
		int liveIndex = -1;

		SectionGpu(long key, SectionMeshData mesh, Buf data, int surfaceRevision) {
			this.key = key;
			this.sx = mesh.sectionX;
			this.sy = mesh.sectionY;
			this.sz = mesh.sectionZ;
			this.quadCount = mesh.quadCount;
			this.cutoutBase = mesh.cutoutBase;
			this.translucentBase = mesh.translucentBase;
			this.data = data;
			this.surfaceRevision = surfaceRevision;
		}

		boolean nearCamera(int x, int y, int z) {
			double dx = sx * 16 + 8 - x;
			double dy = sy * 16 + 8 - y;
			double dz = sz * 16 + 8 - z;
			return OMM_RANGE == 0 || dx * dx + dy * dy + dz * dz <= (double) OMM_RANGE * OMM_RANGE;
		}
	}

	private final Long2ObjectOpenHashMap<SectionGpu> sections = new Long2ObjectOpenHashMap<>();

	private final Long2ObjectLinkedOpenHashMap<SectionMeshData> pending = new Long2ObjectLinkedOpenHashMap<>();

	private final ArrayList<SectionGpu> live = new ArrayList<>();

	private long version = 1;
	private int surfaceRevision;
	private final long[] slotVersion = new long[FrameRing.SLOTS];
	private final int[] slotAnchor = new int[FrameRing.SLOTS * 3];

	private final java.util.BitSet[] slotDirty = new java.util.BitSet[FrameRing.SLOTS];
	{
		for (int i = 0; i < FrameRing.SLOTS; i++) slotDirty[i] = new java.util.BitSet();
	}

	private void markDirty(int index) {
		for (java.util.BitSet b : slotDirty) b.set(index);
	}

	private final Buf[] instanceBuf = new Buf[FrameRing.SLOTS];
	private final Buf[] tableBuf = new Buf[FrameRing.SLOTS];
	private final Buf[] tlasBuf = new Buf[FrameRing.SLOTS];
	private final long[] tlas = new long[FrameRing.SLOTS];
	private final Buf[] scratch = new Buf[FrameRing.SLOTS];
	private final int[] capacity = new int[FrameRing.SLOTS];
	private int liveInstances;

	private final CpuProfile profile;
	private final CpuProfile.Section allocation, compaction, upload, build;

	public AccelManager(VkCtx ctx, FrameRing ring, CpuProfile profile) {
		this.profile = profile;
		allocation = profile.section("section_vma_allocate");
		compaction = profile.section("section_blas_compaction");
		upload = profile.section("section_mesh_upload");
		build = profile.section("section_blas_record");
		this.ctx = ctx;
		this.ring = ring;
		if (COMPACT) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				var info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
						.queryType(VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR)
						.queryCount(BLAS_MAX_PER_FRAME);
				LongBuffer pool = stack.mallocLong(1);
				for (int slot = 0; slot < FrameRing.SLOTS; slot++) {
					Vk.check(vkCreateQueryPool(ctx.device, info, null, pool), "vkCreateQueryPool(BLAS compaction)");
					compactQueries[slot] = pool.get(0);
					queriedSections.add(List.of());
				}
			}
		}

		long bytes = (long) MAX_QUADS * 6 * 4;
		this.indexBuffer = Buf.device(ctx, bytes,
				VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR | VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		Buf staging = Buf.staging(ctx, bytes);
		long p = staging.mapped;
		for (int q = 0; q < MAX_QUADS; q++) {
			int b = q * 4;
			long o = p + (long) q * 24;
			MemoryUtil.memPutInt(o, b);
			MemoryUtil.memPutInt(o + 4, b + 1);
			MemoryUtil.memPutInt(o + 8, b + 2);
			MemoryUtil.memPutInt(o + 12, b);
			MemoryUtil.memPutInt(o + 16, b + 2);
			MemoryUtil.memPutInt(o + 20, b + 3);
		}
		pendingIndexStaging = staging;
	}

	private Buf pendingIndexStaging;

	public void submit(long key, SectionMeshData mesh) {
		SectionMeshData old = pending.put(key, mesh);
		if (old != null) old.close();
	}

	public void remove(long key) {
		SectionMeshData old = pending.remove(key);
		if (old != null) old.close();
		retire(sections.remove(key));
	}

	public void clear() {
		for (SectionMeshData m : pending.values()) m.close();
		pending.clear();
		compactReady.clear();
		for (SectionGpu s : sections.values()) retire(s);
		sections.clear();
		live.clear();
		version++;
	}

	private void addLive(SectionGpu s) {
		if (CHECK && (s.liveIndex >= 0 || live.contains(s) || sections.get(s.key) != s))
			org.slf4j.LoggerFactory.getLogger("pathtracer").error("[pathtracer] addLive inconsistent: liveIndex={} contains={} inMap={}",
					s.liveIndex, live.contains(s), sections.get(s.key) == s, new Throwable());
		s.liveIndex = live.size();
		live.add(s);
		markDirty(s.liveIndex);
		version++;
	}

	private void removeLive(SectionGpu s) {
		int i = s.liveIndex;
		if (CHECK && (i < 0 ? live.contains(s) : live.get(i) != s))
			org.slf4j.LoggerFactory.getLogger("pathtracer").error(
					"[pathtracer] removeLive inconsistent: liveIndex={} contains={}", i, live.contains(s), new Throwable());
		if (i < 0) return;
		SectionGpu last = live.remove(live.size() - 1);
		if (last != s) {
			live.set(i, last);
			last.liveIndex = i;
			markDirty(i);
		}
		s.liveIndex = -1;
		version++;
	}

	public int sectionCount() {
		return sections.size();
	}

	public int pendingCount() {
		return pending.size();
	}

	public long[] sectionMemoryBytes() {
		long data = 0, blas = 0, saved = 0;
		for (SectionGpu s : sections.values()) {
			data += s.data.size;
			if (s.blasBuffer != null) blas += s.blasBuffer.size;
			saved += s.compactedBytesSaved;
		}
		return new long[]{data, blas, saved};
	}

	public int instanceCount() {
		return liveInstances;
	}

	private void retire(SectionGpu s) {
		if (s == null) return;
		removeLive(s);
		retireBlas(s.blas, s.blasBuffer);
		ring.retire(s.data);
	}

	private void retireBlas(long as, Buf buffer) {
		ring.retire(() -> {
			if (as != 0) vkDestroyAccelerationStructureKHR(ctx.device, as, null);
		});
		ring.retire(buffer);
	}

	public void buildPending(VkCommandBuffer cb, int slot) {
		refreshOpacity(cb);
		if (COMPACT) {
			profile.begin(compaction);
			compactSections(cb, slot);
			profile.end(compaction);
		}
		if (pendingIndexStaging != null) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				vkCmdCopyBuffer(cb, pendingIndexStaging.handle, indexBuffer.handle,
						VkBufferCopy.calloc(1, stack).size(indexBuffer.size));
			}
			ring.retire(pendingIndexStaging);
			pendingIndexStaging = null;
			Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
					VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR);
		}
		if (pending.isEmpty() || compactReady.size() >= COMPACTION_BACKLOG_LIMIT) return;
		long t0 = System.nanoTime();

		List<SectionMeshData> meshes = new ArrayList<>();
		long[] keys = new long[Math.min(batchLimit, pending.size())];
		long totalBytes = 0;
		var it = pending.long2ObjectEntrySet().fastIterator();
		while (it.hasNext() && meshes.size() < keys.length && totalBytes < UPLOAD_BYTES_PER_FRAME) {
			var e = it.next();

			long key = e.getLongKey();
			SectionMeshData mesh = e.getValue();
			it.remove();
			if (mesh.isEmpty()) {
				retire(sections.remove(key));
				mesh.close();
				continue;
			}
			keys[meshes.size()] = key;
			meshes.add(mesh);
			totalBytes += mesh.data.remaining();
		}
		List<SectionGpu> batch = new ArrayList<>(meshes.size());
		if (!meshes.isEmpty()) {
			profile.begin(upload);
			if (opacity != null) {
				long bytes = 0;

				for (SectionMeshData mesh : meshes) {
					bytes += (long) (mesh.translucentBase - mesh.cutoutBase) * 8;
				}

				opacity.begin(slot, bytes);
			}


			Buf staging = sectionStaging[slot];
			if (staging == null || staging.size < totalBytes) {
				Buf grown = Buf.staging(ctx, Vk.alignUp(totalBytes, 1L << 20));
				if (staging != null) staging.close();
				staging = sectionStaging[slot] = grown;
			}
			long offset = 0;
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
				for (int i = 0; i < meshes.size(); i++) {
					try (SectionMeshData mesh = meshes.get(i)) {
						long bytes = mesh.data.remaining();
						MemoryUtil.memCopy(MemoryUtil.memAddress(mesh.data), staging.mapped + offset, bytes);
						Buf data = allocateSection(bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
								| VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR);
						region.srcOffset(offset).dstOffset(0).size(bytes);
						vkCmdCopyBuffer(cb, staging.handle, data.handle, region);
						offset += bytes;
						SectionGpu s = new SectionGpu(keys[i], mesh, data, ++surfaceRevision);
						if (opacity != null) opacity.index(slot, mesh, s);
						retire(sections.put(keys[i], s));
						batch.add(s);
					}
				}
			}
		}
		if (!meshes.isEmpty()) profile.end(upload);
		if (batch.isEmpty()) return;
		profile.begin(build);

		Vk.barrier(cb, VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
				VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_2_SHADER_READ_BIT);

		int n = batch.size();
		VkAccelerationStructureBuildGeometryInfoKHR.Buffer infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(n);
		VkAccelerationStructureGeometryKHR.Buffer geoms = VkAccelerationStructureGeometryKHR.calloc(n * 3);
		VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(n * 3);
		PointerBuffer pRanges = MemoryUtil.memAllocPointer(n);
		long[] scratchSizes = new long[n];
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
			LongBuffer pAs = stack.mallocLong(1);
			long totalScratch = 0;
			for (int i = 0; i < n; i++) {
				SectionGpu s = batch.get(i);
				int[] base = {0, s.cutoutBase, s.translucentBase};
				int[] count = {s.cutoutBase, s.translucentBase - s.cutoutBase, s.quadCount - s.translucentBase};

				int[] prims = new int[3];
				for (int k = 0; k < 3; k++) {
					int quads = Math.min(count[k], MAX_QUADS);
					VkAccelerationStructureGeometryKHR geo = geoms.get(i * 3 + k);
					geo.sType$Default()
							.geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
							.flags(k == 0 ? VK_GEOMETRY_OPAQUE_BIT_KHR : VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR);
					geo.geometry().triangles().sType$Default()
							.vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
							.vertexStride(12)
							.maxVertex(Math.max(quads * 4 - 1, 0))
							.indexType(VK_INDEX_TYPE_UINT32);
					geo.geometry().triangles().vertexData().deviceAddress(s.data.address + (long) base[k] * SectionMeshData.POS_BYTES);
					geo.geometry().triangles().indexData().deviceAddress(indexBuffer.address);
					if (k == 1 && s.opacityCount > 0) opacity.attach(stack, geo.geometry().triangles(), s);
					ranges.get(i * 3 + k).primitiveCount(quads * 2);
					prims[k] = quads * 2;
				}
				VkAccelerationStructureBuildGeometryInfoKHR info = infos.get(i).sType$Default()
						.type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
						.flags(s.opacityCount > 0 ? SECTION_BUILD_FLAGS | VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_DISABLE_OPACITY_MICROMAPS_BIT_EXT : SECTION_BUILD_FLAGS)
						.mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
						.geometryCount(3)
						.pGeometries(VkAccelerationStructureGeometryKHR.create(geoms.address(i * 3), 3));
				vkGetAccelerationStructureBuildSizesKHR(ctx.device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info, prims, sizes);

				s.blasBuffer = allocateSection(sizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR);
				Vk.check(vkCreateAccelerationStructureKHR(ctx.device, VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
						.buffer(s.blasBuffer.handle).size(sizes.accelerationStructureSize())
						.type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR), null, pAs), "vkCreateAccelerationStructureKHR(BLAS)");
				s.blas = pAs.get(0);
				s.blasAddress = vkGetAccelerationStructureDeviceAddressKHR(ctx.device,
						VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default().accelerationStructure(s.blas));
				info.dstAccelerationStructure(s.blas);
				scratchSizes[i] = Vk.alignUp(sizes.buildScratchSize(), ctx.asScratchAlignment);
				totalScratch += scratchSizes[i];
				pRanges.put(i, ranges.address(i * 3));
			}

			long scratchBytes = totalScratch + ctx.asScratchAlignment;
			Buf scratchBuf = sectionScratch[slot];
			if (scratchBuf == null || scratchBuf.size < scratchBytes) {
				Buf grown = allocateSection(Vk.alignUp(scratchBytes, 1L << 20), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
				if (scratchBuf != null) scratchBuf.close();
				scratchBuf = sectionScratch[slot] = grown;
			}
			long addr = Vk.alignUp(scratchBuf.address, ctx.asScratchAlignment);
			for (int i = 0; i < n; i++) {
				infos.get(i).scratchData().deviceAddress(addr);
				addr += scratchSizes[i];
			}
			vkCmdBuildAccelerationStructuresKHR(cb, infos, pRanges);
			for (SectionGpu sg : batch) addLive(sg);
			if (COMPACT) {
				LongBuffer handles = stack.mallocLong(n);
				for (SectionGpu section : batch) handles.put(section.blas);
				handles.flip();
				long pool = compactQueries[slot];
				vkCmdResetQueryPool(cb, pool, 0, n);
				Vk.barrier(cb, VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_2_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
						VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR);
				vkCmdWriteAccelerationStructuresPropertiesKHR(cb, handles, VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR, pool, 0);
				queriedSections.set(slot, batch);
			}
		} finally {
			infos.free();
			geoms.free();
			ranges.free();
			MemoryUtil.memFree(pRanges);
		}
		profile.end(build);

		double ms = (System.nanoTime() - t0) / 1e6;
		double perBuild = ms / Math.max(1, batch.size());
		int target = (int) Math.max(1, Math.min(BLAS_MAX_PER_FRAME, BLAS_BUDGET_MS / Math.max(perBuild, 1e-3)));

		batchLimit = Math.min(target, batchLimit + 4);
	}

	private Buf allocateSection(long bytes, int usage) {
		profile.begin(allocation);
		try {
			return Buf.device(ctx, bytes, usage);
		} finally {
			profile.end(allocation);
		}
	}

	private void compactSections(VkCommandBuffer cb, int slot) {
		List<SectionGpu> batch = queriedSections.set(slot, List.of());
		if (batch.isEmpty() && compactReady.isEmpty()) return;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			if (!batch.isEmpty()) {
				LongBuffer sizes = stack.mallocLong(batch.size());
				Vk.check(vkGetQueryPoolResults(ctx.device, compactQueries[slot], 0, batch.size(), sizes,
						Long.BYTES, VK_QUERY_RESULT_64_BIT), "vkGetQueryPoolResults(BLAS compaction)");
				for (int i = 0; i < batch.size(); i++) {
					SectionGpu section = batch.get(i);
					long size = sizes.get(i);
					if (section.liveIndex >= 0 && size > 0 && size < section.blasBuffer.size) {
						compactReady.add(new CompactCandidate(section, size));
					}
				}
			}
			var create = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
					.type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);
			var copy = VkCopyAccelerationStructureInfoKHR.calloc(stack).sType$Default()
					.mode(VK_COPY_ACCELERATION_STRUCTURE_MODE_COMPACT_KHR);
			var address = VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default();
			LongBuffer handle = stack.mallocLong(1);
			long started = System.nanoTime();
			while (!compactReady.isEmpty() && System.nanoTime() - started < COMPACTION_BUDGET_NANOS) {
				CompactCandidate candidate = compactReady.remove();
				SectionGpu section = candidate.section;
				if (section.liveIndex < 0 || pending.containsKey(section.key)) continue;
				long size = candidate.size;
				Buf buffer = allocateSection(size, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR);
				int result = vkCreateAccelerationStructureKHR(ctx.device, create.buffer(buffer.handle).size(size), null, handle);
				if (result != VK_SUCCESS) {
					buffer.close();
					Vk.check(result, "vkCreateAccelerationStructureKHR(compacted BLAS)");
				}
				long compact = handle.get(0);
				vkCmdCopyAccelerationStructureKHR(cb, copy.src(section.blas).dst(compact));
				section.compactedBytesSaved = section.blasBuffer.size - size;
				retireBlas(section.blas, section.blasBuffer);
				section.blas = compact;
				section.blasBuffer = buffer;
				section.blasAddress = vkGetAccelerationStructureDeviceAddressKHR(ctx.device, address.accelerationStructure(compact));
				markDirty(section.liveIndex);
				version++;
			}
		}

	}

	public long buildTlas(VkCommandBuffer cb, int slot, int anchorX, int anchorY, int anchorZ, DynamicBlas[] dynamic, int[] dynamicMasks) {
		int sectionCount = live.size();
		int count = sectionCount;
		for (DynamicBlas d : dynamic) if (d.quadCount > 0) count++;
		liveInstances = count;
		if (count == 0) return 0;
		boolean grown = ensureCapacity(slot, count);

		long inst = instanceBuf[slot].mapped;
		long table = tableBuf[slot].mapped;

		boolean anchorMoved = slotAnchor[slot * 3] != anchorX || slotAnchor[slot * 3 + 1] != anchorY || slotAnchor[slot * 3 + 2] != anchorZ;
		java.util.BitSet dirty = slotDirty[slot];
		if (grown || anchorMoved || slotVersion[slot] == 0) {
			for (int i = 0; i < sectionCount; i++) writeSection(inst, table, i, live.get(i), anchorX, anchorY, anchorZ);
			dirty.clear();
			slotVersion[slot] = version;
		} else if (slotVersion[slot] != version) {

			for (int i = dirty.nextSetBit(0); i >= 0 && i < sectionCount; i = dirty.nextSetBit(i + 1))
				writeSection(inst, table, i, live.get(i), anchorX, anchorY, anchorZ);
			dirty.clear();
			slotVersion[slot] = version;
		}
		if (slotVersion[slot] == version) {
			slotAnchor[slot * 3] = anchorX;
			slotAnchor[slot * 3 + 1] = anchorY;
			slotAnchor[slot * 3 + 2] = anchorZ;
		}
		if (CHECK) verify(inst, table, sectionCount);
		int i = sectionCount;

		for (int d = 0; d < dynamic.length; d++) {
			DynamicBlas db = dynamic[d];
			if (db.quadCount == 0) continue;
			long e = table + (long) i * SECTION_ENTRY_BYTES;
			MemoryUtil.memPutLong(e, db.dataAddress);
			MemoryUtil.memPutInt(e + 8, db.quadCount);
			MemoryUtil.memPutInt(e + 12, db.quadCount);
			MemoryUtil.memPutInt(e + 16, db.quadCount);
			MemoryUtil.memPutInt(e + 20, 0);
			long o = inst + (long) i * 64;
			for (int k = 0; k < 12; k++) MemoryUtil.memPutFloat(o + k * 4L, (k == 0 || k == 5 || k == 10) ? 1 : 0);
			MemoryUtil.memPutInt(o + 48, (i & 0xFFFFFF) | (dynamicMasks[d] << 24));
			MemoryUtil.memPutInt(o + 52, VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR << 24);
			MemoryUtil.memPutLong(o + 56, db.address);
			i++;
		}

		Vk.barrier(cb, VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_2_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
				VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR);

		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkAccelerationStructureGeometryKHR.Buffer geo = VkAccelerationStructureGeometryKHR.calloc(1, stack).sType$Default()
					.geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR);
			geo.geometry().instances().sType$Default().arrayOfPointers(false);
			geo.geometry().instances().data().deviceAddress(instanceBuf[slot].address);
			VkAccelerationStructureBuildGeometryInfoKHR.Buffer info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack).sType$Default()
					.type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
					.flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
					.mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
					.dstAccelerationStructure(tlas[slot])
					.geometryCount(1)
					.pGeometries(geo);
			info.scratchData().deviceAddress(Vk.alignUp(scratch[slot].address, ctx.asScratchAlignment));
			VkAccelerationStructureBuildRangeInfoKHR.Buffer range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack).primitiveCount(i);
			vkCmdBuildAccelerationStructuresKHR(cb, info, stack.pointers(range));
		}
		Vk.barrier(cb, VK_PIPELINE_STAGE_2_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_ACCESS_2_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
				VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_2_SHADER_READ_BIT);
		return tlas[slot];
	}

	private static final boolean CHECK = String.valueOf(System.getenv("PATHTRACER_DEBUG")).contains("checktlas");

	private void verify(long inst, long table, int n) {
		java.util.HashSet<Long> seen = new java.util.HashSet<>();
		for (int i = 0; i < n; i++) {
			SectionGpu s = live.get(i);
			long blasRef = MemoryUtil.memGetLong(inst + (long) i * 64 + 56);
			long dataRef = MemoryUtil.memGetLong(table + (long) i * SECTION_ENTRY_BYTES);
			int custom = MemoryUtil.memGetInt(inst + (long) i * 64 + 48) & 0xFFFFFF;
			if (blasRef != s.blasAddress || dataRef != s.data.address || custom != i || s.liveIndex != i || !seen.add(s.blasAddress)
					|| sections.get(s.key) != s) {
				org.slf4j.LoggerFactory.getLogger("pathtracer").error(
						"[pathtracer] TLAS check failed at {}: blasRef={} expected={} dataRef={} expected={} custom={} liveIndex={} inMap={}",
						i, Long.toHexString(blasRef), Long.toHexString(s.blasAddress), Long.toHexString(dataRef),
						Long.toHexString(s.data.address), custom, s.liveIndex, sections.get(s.key) == s);
				return;
			}
		}
	}

	private void writeSection(long inst, long table, int i, SectionGpu s, int anchorX, int anchorY, int anchorZ) {
		long e = table + (long) i * SECTION_ENTRY_BYTES;
		MemoryUtil.memPutLong(e, s.data.address);
		MemoryUtil.memPutInt(e + 8, s.quadCount);
		MemoryUtil.memPutInt(e + 12, s.cutoutBase);
		MemoryUtil.memPutInt(e + 16, s.translucentBase);
		MemoryUtil.memPutInt(e + 20, s.surfaceRevision);
		long o = inst + (long) i * 64;

		MemoryUtil.memPutFloat(o, 1);
		MemoryUtil.memPutFloat(o + 4, 0);
		MemoryUtil.memPutFloat(o + 8, 0);
		MemoryUtil.memPutFloat(o + 12, s.sx * 16 - anchorX);
		MemoryUtil.memPutFloat(o + 16, 0);
		MemoryUtil.memPutFloat(o + 20, 1);
		MemoryUtil.memPutFloat(o + 24, 0);
		MemoryUtil.memPutFloat(o + 28, s.sy * 16 - anchorY);
		MemoryUtil.memPutFloat(o + 32, 0);
		MemoryUtil.memPutFloat(o + 36, 0);
		MemoryUtil.memPutFloat(o + 40, 1);
		MemoryUtil.memPutFloat(o + 44, s.sz * 16 - anchorZ);
		MemoryUtil.memPutInt(o + 48, (i & 0xFFFFFF) | (MASK_TERRAIN << 24));
		int flags = VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR;

		if (s.opacityCount > 0 && !s.nearCamera(cameraX, cameraY, cameraZ)) {
			flags |= VK_GEOMETRY_INSTANCE_DISABLE_OPACITY_MICROMAPS_BIT_EXT;
		}

		MemoryUtil.memPutInt(o + 52, flags << 24);
		MemoryUtil.memPutLong(o + 56, s.blasAddress);
	}

	public long tableAddress(int slot) {
		return tableBuf[slot] == null ? 0 : tableBuf[slot].address;
	}

	private boolean ensureCapacity(int slot, int count) {
		if (capacity[slot] >= count && tlas[slot] != 0) return false;
		int cap = Math.max(1024, Integer.highestOneBit(count) << 1);
		ring.retire(instanceBuf[slot]);
		ring.retire(tableBuf[slot]);
		ring.retire(tlasBuf[slot]);
		ring.retire(scratch[slot]);
		final long old = tlas[slot];
		ring.retire(() -> {
			if (old != 0) vkDestroyAccelerationStructureKHR(ctx.device, old, null);
		});
		instanceBuf[slot] = Buf.dynamic(ctx, (long) cap * 64, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR);
		tableBuf[slot] = Buf.dynamic(ctx, (long) cap * SECTION_ENTRY_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkAccelerationStructureGeometryKHR.Buffer geo = VkAccelerationStructureGeometryKHR.calloc(1, stack).sType$Default()
					.geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR);
			geo.geometry().instances().sType$Default();
			VkAccelerationStructureBuildGeometryInfoKHR info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(stack).sType$Default()
					.type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
					.flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
					.geometryCount(1)
					.pGeometries(geo);
			VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
			vkGetAccelerationStructureBuildSizesKHR(ctx.device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info, stack.ints(cap), sizes);
			tlasBuf[slot] = Buf.device(ctx, sizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR);
			scratch[slot] = Buf.device(ctx, sizes.buildScratchSize() + ctx.asScratchAlignment, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			LongBuffer p = stack.mallocLong(1);
			Vk.check(vkCreateAccelerationStructureKHR(ctx.device, VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
					.buffer(tlasBuf[slot].handle).size(sizes.accelerationStructureSize())
					.type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR), null, p), "vkCreateAccelerationStructureKHR(TLAS)");
			tlas[slot] = p.get(0);
		}
		capacity[slot] = cap;
		return true;
	}

	@Override
	public void close() {
		clear();
		for (int s = 0; s < FrameRing.SLOTS; s++) {
			if (tlas[s] != 0) vkDestroyAccelerationStructureKHR(ctx.device, tlas[s], null);
			if (sectionStaging[s] != null) sectionStaging[s].close();
			if (sectionScratch[s] != null) sectionScratch[s].close();
			if (compactQueries[s] != 0) vkDestroyQueryPool(ctx.device, compactQueries[s], null);
			if (instanceBuf[s] != null) instanceBuf[s].close();
			if (tableBuf[s] != null) tableBuf[s].close();
			if (tlasBuf[s] != null) tlasBuf[s].close();
			if (scratch[s] != null) scratch[s].close();
		}
		if (pendingIndexStaging != null) pendingIndexStaging.close();
		if (opacity != null) opacity.close();
		indexBuffer.close();
	}
}
