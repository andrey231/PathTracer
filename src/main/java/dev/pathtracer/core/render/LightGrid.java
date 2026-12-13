package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.core.vk.Vk;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.lwjgl.vulkan.VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;

public final class LightGrid implements AutoCloseable {
	public static final int LIGHT_BYTES = 32;

	public static final int MAX_PER_CELL = 64;
	private static final long MIN_REBUILD_NANOS = 250_000_000L;
	private static final int UPLOAD_BYTES_PER_FRAME = 2 << 20;
	private static final int COPY_CHUNK_BYTES = 256 << 10;
	private static final long UPLOAD_BUDGET_NANOS = 700_000L;

	private static final class Grid {
		final int originX, originY, originZ, dimX, dimY, dimZ, lightCount, anchorX, anchorY, anchorZ, worldEpoch, lightRevision;
		ByteBuffer lights, cells, indices;

		Grid(int originX, int originY, int originZ, int dimX, int dimY, int dimZ, int lightCount,
				int anchorX, int anchorY, int anchorZ, int worldEpoch, int lightRevision,
			 ByteBuffer lights, ByteBuffer cells, ByteBuffer indices) {
			this.originX = originX;
			this.originY = originY;
			this.originZ = originZ;
			this.dimX = dimX;
			this.dimY = dimY;
			this.dimZ = dimZ;
			this.lightCount = lightCount;
			this.anchorX = anchorX;
			this.anchorY = anchorY;
			this.anchorZ = anchorZ;
			this.worldEpoch = worldEpoch;
			this.lightRevision = lightRevision;
			this.lights = lights;
			this.cells = cells;
			this.indices = indices;
		}

		void free() {
			if (lights != null) MemoryUtil.memFree(lights);
			if (cells != null) MemoryUtil.memFree(cells);
			if (indices != null) MemoryUtil.memFree(indices);
			lights = cells = indices = null;
		}
	}

	private final VkCtx ctx;
	private final FrameRing ring;
	private final Long2ObjectOpenHashMap<int[]> bySection = new Long2ObjectOpenHashMap<>();
	private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "pathtracer-lightgrid");
		t.setDaemon(true);
		return t;
	});

	private boolean dirty = true;
	private int builtCamX = Integer.MIN_VALUE, builtCamY, builtCamZ, builtRadius, builtAnchorX, builtAnchorY, builtAnchorZ;

	private final java.util.concurrent.atomic.AtomicReference<Grid> ready = new java.util.concurrent.atomic.AtomicReference<>();
	private volatile boolean building;
	private long lastStart;
	private volatile int worldEpoch;
	private int lightRevision;

	private Grid current;
	private Buf gridBuffer, spareBuffer;
	private long spareLastFrame;
	private long cellsOffset, indicesOffset;
	private Grid uploading;
	private long uploadCells, uploadIndices;
	private int uploadPart, uploadOffset;

	public LightGrid(VkCtx ctx, FrameRing ring) {
		this.ctx = ctx;
		this.ring = ring;
	}

	public void setSectionLights(long sectionKey, int[] lights) {
		int[] old = lights.length == 0 ? bySection.remove(sectionKey) : bySection.put(sectionKey, lights);
		if ((old != null || lights.length != 0) && !java.util.Arrays.equals(old, lights)) {
			dirty = true;
			lightRevision++;
		}
	}

	public void clear() {
		worldEpoch++;
		lightRevision++;
		bySection.clear();
		dirty = true;
		current = null;
		Grid old = ready.getAndSet(null);
		if (old != null) old.free();
		cancelUpload();
	}

	public void update(int camSX, int camSY, int camSZ, int radius, int minSectionY, int maxSectionY, int anchorX, int anchorY, int anchorZ) {
		boolean moved = camSX != builtCamX || camSY != builtCamY || camSZ != builtCamZ || radius != builtRadius
				|| anchorX != builtAnchorX || anchorY != builtAnchorY || anchorZ != builtAnchorZ;
		if (!moved && !dirty) return;
		long now = System.nanoTime();
		if (building || now - lastStart < MIN_REBUILD_NANOS) return;
		building = true;
		lastStart = now;
		dirty = false;
		builtCamX = camSX;
		builtCamY = camSY;
		builtCamZ = camSZ;
		builtRadius = radius;
		builtAnchorX = anchorX;
		builtAnchorY = anchorY;
		builtAnchorZ = anchorZ;

		List<int[]> snapshot = new ArrayList<>(bySection.values());
		int epoch = worldEpoch;
		int revision = lightRevision;
		worker.execute(() -> {
			try {
				Grid g = build(snapshot, camSX, camSZ, radius, minSectionY, maxSectionY, anchorX, anchorY, anchorZ, epoch, revision);
				Grid superseded = ready.getAndSet(g);
				if (superseded != null) superseded.free();
				if (epoch != worldEpoch && ready.compareAndSet(g, null)) g.free();
			} catch (Throwable t) {
				org.slf4j.LoggerFactory.getLogger("pathtracer").error("[pathtracer] light grid build failed", t);
			} finally {
				building = false;
			}
		});
	}

	private static Grid build(List<int[]> sections, int camSX, int camSZ, int radius, int minSectionY, int maxSectionY,
							  int anchorX, int anchorY, int anchorZ, int epoch, int revision) {
		int originX = camSX - radius, originZ = camSZ - radius, originY = minSectionY;
		int dimX = radius * 2 + 1, dimZ = dimX, dimY = Math.max(1, maxSectionY - minSectionY + 1);
		int cellCount = dimX * dimY * dimZ;

		int n = 0;
		for (int[] a : sections) n += a.length / 5;

		int[] lights = new int[n * 5];
		int[] levelCount = new int[16];
		for (int[] a : sections) for (int i = 3; i < a.length; i += 5) levelCount[Math.min(15, Math.max(0, a[i]))]++;
		int[] next = new int[16];
		for (int lv = 15, pos = 0; lv >= 0; lv--) {
			next[lv] = pos;
			pos += levelCount[lv];
		}
		for (int[] a : sections) {
			for (int i = 0; i < a.length; i += 5) {
				int lv = Math.min(15, Math.max(0, a[i + 3]));
				System.arraycopy(a, i, lights, next[lv]++ * 5, 5);
			}
		}

		int[] cells = new int[cellCount * 2];
		int[] fill = new int[cellCount];
		ByteBuffer indexBytes = null;
		for (int pass = 0; pass < 2; pass++) {
			for (int l = 0; l < n; l++) {
				int x = lights[l * 5], y = lights[l * 5 + 1], z = lights[l * 5 + 2], level = lights[l * 5 + 3];
				int r = level + 1;
				int cx0 = Math.max((x - r) >> 4, originX) - originX, cx1 = Math.min((x + r) >> 4, originX + dimX - 1) - originX;
				int cy0 = Math.max((y - r) >> 4, originY) - originY, cy1 = Math.min((y + r) >> 4, originY + dimY - 1) - originY;
				int cz0 = Math.max((z - r) >> 4, originZ) - originZ, cz1 = Math.min((z + r) >> 4, originZ + dimZ - 1) - originZ;
				for (int cz = cz0; cz <= cz1; cz++) {
					for (int cy = cy0; cy <= cy1; cy++) {
						for (int cx = cx0; cx <= cx1; cx++) {
							int c = (cz * dimY + cy) * dimX + cx;
							if (pass == 0) {
								if (cells[c * 2 + 1] < MAX_PER_CELL) {
									cells[c * 2 + 1]++;
								}
							} else if (fill[c] < cells[c * 2 + 1]) {
								indexBytes.putInt((cells[c * 2] + fill[c]++) * Integer.BYTES, l);
							}
						}
					}
				}
			}
			if (pass == 0) {
				int offset = 0;
				for (int c = 0; c < cellCount; c++) {
					cells[c * 2] = offset;
					offset += cells[c * 2 + 1];
				}
				indexBytes = MemoryUtil.memAlloc(Math.max(offset, 1) * Integer.BYTES);
			}
		}

		ByteBuffer lightBytes = MemoryUtil.memAlloc(Math.max(n, 1) * LIGHT_BYTES);
		long lp = MemoryUtil.memAddress(lightBytes);
		for (int l = 0; l < n; l++) {
			long o = lp + (long) l * LIGHT_BYTES;
			int rgb = lights[l * 5 + 4];
			MemoryUtil.memPutFloat(o, lights[l * 5] - anchorX + 0.5f);
			MemoryUtil.memPutFloat(o + 4, lights[l * 5 + 1] - anchorY + 0.5f);
			MemoryUtil.memPutFloat(o + 8, lights[l * 5 + 2] - anchorZ + 0.5f);
			MemoryUtil.memPutFloat(o + 12, lights[l * 5 + 3]);
			MemoryUtil.memPutFloat(o + 16, ((rgb >> 16) & 0xFF) / 255f);
			MemoryUtil.memPutFloat(o + 20, ((rgb >> 8) & 0xFF) / 255f);
			MemoryUtil.memPutFloat(o + 24, (rgb & 0xFF) / 255f);
			MemoryUtil.memPutFloat(o + 28, 0);
		}
		int[] lightSignatures = new int[n];
		for (int l = 0; l < n; l++) {
			int hash = 1;
			for (int field = 0; field < 5; field++) hash = 31 * hash + lights[l * 5 + field];
			hash ^= hash >>> 16;
			hash *= 0x7feb352d;
			lightSignatures[l] = hash ^ (hash >>> 15);
		}
		ByteBuffer cellBytes = MemoryUtil.memAlloc(cellCount * 16);
		long cp = MemoryUtil.memAddress(cellBytes);
		for (int c = 0; c < cellCount; c++, cp += 16) {
			int offset = cells[c * 2], count = cells[c * 2 + 1], signature = count;
			for (int i = 0; i < count; i++) {
				signature += lightSignatures[indexBytes.getInt((offset + i) * Integer.BYTES)];
			}
			MemoryUtil.memPutInt(cp, offset);
			MemoryUtil.memPutInt(cp + 4, count);
			MemoryUtil.memPutInt(cp + 8, signature);
			MemoryUtil.memPutInt(cp + 12, 0);
		}
		return new Grid(originX, originY, originZ, dimX, dimY, dimZ, n, anchorX, anchorY, anchorZ, epoch, revision, lightBytes, cellBytes, indexBytes);
	}

	public void upload(int ax, int ay, int az) {
		if (current != null && !matches(current, ax, ay, az)) current = null;
		if (uploading != null && !matches(uploading, ax, ay, az)) cancelUpload();
		if (uploading == null && ready.get() != null && (spareBuffer == null || ring.completed() >= spareLastFrame)) {
			Grid g = ready.getAndSet(null);
			if (g != null) {
				if (matches(g, ax, ay, az)) {
					uploading = g;
					uploadPart = uploadOffset = 0;
					uploadCells = Vk.alignUp(g.lights.remaining(), 16);
					uploadIndices = Vk.alignUp(uploadCells + g.cells.remaining(), 16);
				} else {
					g.free();
				}
			}
		}

		if (uploading != null) {
			long started = System.nanoTime();
			long bytes = uploadIndices + uploading.indices.remaining();
			if (spareBuffer == null || spareBuffer.size < bytes) {
				long capacity = spareBuffer == null ? bytes : Math.max(bytes, spareBuffer.size + (spareBuffer.size >> 1));
				Buf grown = Buf.dynamic(ctx, Vk.alignUp(capacity, 1L << 20), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
				if (spareBuffer != null) spareBuffer.close();
				spareBuffer = grown;
			}
			int budget = UPLOAD_BYTES_PER_FRAME;
			while (uploadPart < 3 && budget > 0 && System.nanoTime() - started < UPLOAD_BUDGET_NANOS) {
				ByteBuffer data = switch (uploadPart) {
					case 0 -> uploading.lights;
					case 1 -> uploading.cells;
					default -> uploading.indices;
				};
				long offset = uploadPart == 0 ? 0 : uploadPart == 1 ? uploadCells : uploadIndices;
				int size = Math.min(Math.min(budget, COPY_CHUNK_BYTES), data.remaining() - uploadOffset);
				if (size > 0) {
					MemoryUtil.memCopy(MemoryUtil.memAddress(data) + uploadOffset, spareBuffer.mapped + offset + uploadOffset, size);
				}
				budget -= size;
				uploadOffset += size;
				if (uploadOffset == data.remaining()) {
					uploadPart++;
					uploadOffset = 0;
				}
			}
			if (uploadPart == 3) {
				Buf previous = gridBuffer;
				gridBuffer = spareBuffer;
				spareBuffer = previous;
				spareLastFrame = ring.frameValue() - 1;
				cellsOffset = uploadCells;
				indicesOffset = uploadIndices;
				current = uploading;
				cancelUpload();
			}
		}
		if (gridBuffer == null) {
			gridBuffer = Buf.dynamic(ctx, 16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			MemoryUtil.memPutLong(gridBuffer.mapped, 0);
		}
	}

	private boolean matches(Grid grid, int ax, int ay, int az) {
		return grid.worldEpoch == worldEpoch && grid.anchorX == ax && grid.anchorY == ay && grid.anchorZ == az;
	}

	private void cancelUpload() {
		if (uploading != null) uploading.free();
		uploading = null;
	}

	public long lightsAddress(int slot) { return gridBuffer.address; }
	public long cellsAddress(int slot) { return gridBuffer.address + cellsOffset; }
	public long indicesAddress(int slot) { return gridBuffer.address + indicesOffset; }

	public int publishedLightRevision() { return current == null ? 0 : current.lightRevision; }

	public int originX(int slot) { return current == null ? 0 : current.originX; }
	public int originY(int slot) { return current == null ? 0 : current.originY; }
	public int originZ(int slot) { return current == null ? 0 : current.originZ; }
	public int dimX(int slot) { return current == null ? 0 : current.dimX; }
	public int dimY(int slot) { return current == null ? 0 : current.dimY; }
	public int dimZ(int slot) { return current == null ? 0 : current.dimZ; }
	public int lightCount(int slot) { return current == null ? 0 : current.lightCount; }

	public int lightCount() {
		return current == null ? 0 : current.lightCount;
	}

	public long memoryBytes() {
		return (gridBuffer == null ? 0 : gridBuffer.size) + (spareBuffer == null ? 0 : spareBuffer.size);
	}

	@Override
	public void close() {
		worker.shutdownNow();
		clear();
		if (gridBuffer != null) gridBuffer.close();
		if (spareBuffer != null) spareBuffer.close();
		Grid l = ready.getAndSet(null);
		if (l != null) l.free();
	}
}
