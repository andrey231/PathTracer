package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.VkCtx;

import static dev.pathtracer.core.render.FrameUniformWriter.FOG_SLICES;
import static org.lwjgl.vulkan.VK13.*;

final class LightingBuffers implements AutoCloseable {
	static final int RR_CACHE_UPDATES = 32768;
	private static final int CACHE_BANK_SIZE = 1 << 17;
	private static final int CACHE_ENTRY_BYTES = 64;
	private static final int SURFACE_BYTES = 64;
	private static final int HISTORY_BYTES = 32;
	private static final int FILTER_BYTES = 16;
	private static final int DIRECT_RESERVOIR_BYTES = 16;
	private static final int PATH_RESERVOIR_BYTES = 32;

	private final VkCtx ctx;
	private final FrameRing ring;
	private final int historyUsage;
	private Buf surfaces;
	private final Buf[] directReservoirs = new Buf[2];
	private final Buf[] indirectReservoirs = new Buf[2];
	private final Buf[] fogVolumes = new Buf[FrameRing.SLOTS];
	private final Buf[] history = new Buf[2];
	private final Buf[] specularHistory = new Buf[2];
	private Buf filteredDiffuse;
	private Buf filteredSpecular;
	private Buf worldCache;
	private Buf cacheUpdates;
	private int width;
	private int height;

	LightingBuffers(VkCtx ctx, FrameRing ring, boolean profileQueue) {
		this.ctx = ctx;
		this.ring = ring;
		historyUsage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | (profileQueue ? VK_BUFFER_USAGE_TRANSFER_SRC_BIT : 0);
	}

	int width() {
		return width;
	}

	int height() {
		return height;
	}

	long queueHandle(int frameIndex) {
		return history[frameIndex & 1].handle;
	}

	boolean restirDiActive() {
		return directReservoirs[0] != null;
	}

	boolean restirGiActive() {
		return indirectReservoirs[0] != null;
	}

	long worldCacheBytes() {
		return size(worldCache) + size(cacheUpdates);
	}

	long giBufferBytes() {
		return size(fogVolumes) + size(directReservoirs) + size(indirectReservoirs) + size(surfaces)
				+ size(history) + size(specularHistory) + size(filteredDiffuse) + size(filteredSpecular);
	}

	private static long size(Buf buffer) {
		return buffer == null ? 0 : buffer.size;
	}

	private static long size(Buf[] buffers) {
		long bytes = 0;

		for (Buf buffer : buffers) {
			bytes += size(buffer);
		}

		return bytes;
	}

	void prepareFog(int slot, int tilesX, int tilesY, boolean enabled) {
		long bytes = enabled ? (long) tilesX * tilesY * FOG_SLICES * 8 : 0;
		fogVolumes[slot] = resize(fogVolumes[slot], bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
	}

	boolean prepareGi(int width, int height, FrameParams f, boolean fullResDiffuse) {
		boolean indirect = f.diffuseGi || f.specularGi;
		long pixels = (long) width * height;
		long historyPixels = Math.ceilDiv((long) width, 2) * Math.ceilDiv((long) height, 2);
		long diffusePixels = fullResDiffuse ? pixels : historyPixels;
		boolean paths = f.restirGi && f.diffuseGi && f.giDenoise;
		long directBytes = indirect && f.giDenoise ? pixels * DIRECT_RESERVOIR_BYTES : 0;
		long pathBytes = paths ? diffusePixels * PATH_RESERVOIR_BYTES : 0;
		boolean reset = resizePair(directReservoirs, directBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		reset |= resizePair(indirectReservoirs, pathBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);

		if (!indirect) return true;

		if (width != this.width || height != this.height) {
			surfaces = resize(surfaces, pixels * SURFACE_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			resizePair(history, historyPixels * HISTORY_BYTES, historyUsage);
			resizePair(specularHistory, 0, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			ring.retire(filteredDiffuse);
			ring.retire(filteredSpecular);
			filteredDiffuse = null;
			filteredSpecular = null;
			this.width = width;
			this.height = height;
			reset = true;
		}

		if (f.specularGi) {
			reset |= resizePair(specularHistory, historyPixels * HISTORY_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		}

		if (f.giDenoise && f.diffuseGi && filteredDiffuse == null) {
			filteredDiffuse = Buf.device(ctx, historyPixels * FILTER_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		}

		if (f.giDenoise && f.specularGi && filteredSpecular == null) {
			filteredSpecular = Buf.device(ctx, historyPixels * FILTER_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		}

		return reset;
	}

	private boolean resizePair(Buf[] buffers, long bytes, int usage) {
		boolean changed = false;

		for (int i = 0; i < buffers.length; i++) {
			Buf old = buffers[i];
			buffers[i] = resize(old, bytes, usage);
			changed |= old != buffers[i];
		}

		return changed;
	}

	private Buf resize(Buf old, long bytes, int usage) {
		if (size(old) == bytes) return old;

		Buf next = bytes == 0 ? null : Buf.device(ctx, bytes, usage);
		ring.retire(old);
		return next;
	}

	long allocateWorldCache() {
		if (worldCache != null) return VK_NULL_HANDLE;

		Buf cache = Buf.device(ctx, 2L * CACHE_BANK_SIZE * CACHE_ENTRY_BYTES,
				VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT);

		try {
			cacheUpdates = Buf.device(ctx, (long) RR_CACHE_UPDATES * CACHE_ENTRY_BYTES, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		} catch (RuntimeException | Error failure) {
			cache.close();
			throw failure;
		}

		worldCache = cache;
		return cache.handle;
	}

	private static long address(Buf buffer) {
		return buffer == null ? 0L : buffer.address;
	}

	void writeAddresses(FrameUniforms u, int slot, int frameIndex, FrameParams f, boolean cacheEnabled) {
		int current = frameIndex & 1;
		int previous = current ^ 1;
		u.fogAddress(address(fogVolumes[slot]));
		u.currentDiAddr(address(directReservoirs[current]));
		u.previousDiAddr(address(directReservoirs[previous]));
		u.currentPathAddr(address(indirectReservoirs[current]));
		u.previousPathAddr(address(indirectReservoirs[previous]));

		if (!f.diffuseGi && !f.specularGi) return;

		u.surfacesAddr(surfaces.address);
		u.currentGiAddr(history[current].address);
		u.previousGiAddr(history[previous].address);
		u.currentSpecularAddr(f.specularGi ? specularHistory[current].address : 0L);
		u.previousSpecularAddr(f.specularGi ? specularHistory[previous].address : 0L);
		u.filteredDiffuseAddr(f.giDenoise && f.diffuseGi ? filteredDiffuse.address : 0L);
		u.filteredSpecularAddr(f.giDenoise && f.specularGi ? filteredSpecular.address : 0L);
		u.worldCacheAddr(cacheEnabled ? worldCache.address : 0L);
		u.cacheUpdatesAddr(cacheEnabled ? cacheUpdates.address : 0L);
	}

	@Override
	public void close() {
		close(fogVolumes);
		close(directReservoirs);
		close(indirectReservoirs);
		close(history);
		close(specularHistory);
		close(surfaces, filteredDiffuse, filteredSpecular, worldCache, cacheUpdates);
	}

	private static void close(Buf... buffers) {
		for (Buf buffer : buffers) {
			if (buffer != null) buffer.close();
		}
	}
}
