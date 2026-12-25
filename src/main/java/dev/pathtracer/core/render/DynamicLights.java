package dev.pathtracer.core.render;

import dev.pathtracer.core.vk.Buf;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.VkCtx;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.vulkan.VK13.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;

final class DynamicLights implements AutoCloseable {
	private static final int ENTITY_BUCKETS = 512;
	private static final int ENTITY_REACH = 8;
	private static final int CELLS_PER_LIGHT = 8;
	private static final int NODE_WORDS = 2;
	private static final int EMITTER_FLOATS = 6;
	private final VkCtx ctx;
	private final FrameRing ring;
	private final Buf[] buffers = new Buf[FrameRing.SLOTS];

	DynamicLights(VkCtx ctx, FrameRing ring) {
		this.ctx = ctx;
		this.ring = ring;
	}

	void prepare() {
		for (int slot = 0; slot < buffers.length; slot++) {
			buffers[slot] = Buf.dynamic(ctx, 4096, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		}
	}

	void upload(int slot, FrameUniforms u, FrameParams f, int ax, int ay, int az, FloatArrayList emitters) {
		int count = emitters.size() / EMITTER_FLOATS;
		long words = ENTITY_BUCKETS + (long) NODE_WORDS * CELLS_PER_LIGHT * count;
		long bytes = (long) count * LightGrid.LIGHT_BYTES + words * Integer.BYTES;

		if (buffers[slot].size < bytes) {
			long capacity = Long.highestOneBit(bytes - 1) << 1;
			Buf next = Buf.dynamic(ctx, capacity, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			ring.retire(buffers[slot]);
			buffers[slot] = next;
		}

		long dst = buffers[slot].mapped;
		float ox = (float) (f.camX - ax), oy = (float) (f.camY - ay), oz = (float) (f.camZ - az);
		long buckets = dst + (long) count * LightGrid.LIGHT_BYTES;
		if (count > 0) MemoryUtil.memSet(buckets, 0, ENTITY_BUCKETS * Integer.BYTES);

		for (int i = 0; i < count; i++, dst += LightGrid.LIGHT_BYTES) {
			int src = i * EMITTER_FLOATS;
			float x = emitters.getFloat(src) + ox;
			float y = emitters.getFloat(src + 1) + oy;
			float z = emitters.getFloat(src + 2) + oz;
			putVec4(dst, x, y, z, ENTITY_REACH - 1);
			putVec4(dst + 16, emitters.getFloat(src + 3), emitters.getFloat(src + 4), emitters.getFloat(src + 5), 0);
			indexEmitter(buckets, i, x, y, z);
		}

		u.dynamicLightsAddr(buffers[slot].address);
		u.dynamicLightCount(count);
	}

	private static void indexEmitter(long buckets, int index, float x, float y, float z) {
		int minX = (int) Math.floor((x - ENTITY_REACH) / 16.0);
		int minY = (int) Math.floor((y - ENTITY_REACH) / 16.0);
		int minZ = (int) Math.floor((z - ENTITY_REACH) / 16.0);

		for (int i = 0; i < CELLS_PER_LIGHT; i++) {
			int cx = minX + (i & 1);
			int cy = minY + ((i >> 1) & 1);
			int cz = minZ + (i >> 2);
			int bucket = (cx & 7) | ((cy & 7) << 3) | ((cz & 7) << 6);
			int entry = ENTITY_BUCKETS + NODE_WORDS * (index * CELLS_PER_LIGHT + i);
			long head = buckets + (long) bucket * Integer.BYTES;
			long node = buckets + (long) entry * Integer.BYTES;
			MemoryUtil.memPutInt(node, index);
			MemoryUtil.memPutInt(node + Integer.BYTES, MemoryUtil.memGetInt(head));
			MemoryUtil.memPutInt(head, entry);
		}
	}

	private static void putVec4(long p, float x, float y, float z, float w) {
		MemoryUtil.memPutFloat(p, x);
		MemoryUtil.memPutFloat(p + 4, y);
		MemoryUtil.memPutFloat(p + 8, z);
		MemoryUtil.memPutFloat(p + 12, w);
	}

	@Override
	public void close() {
		for (Buf buffer : buffers) {
			if (buffer != null) buffer.close();
		}
	}
}
