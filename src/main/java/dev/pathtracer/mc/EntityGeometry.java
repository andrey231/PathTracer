package dev.pathtracer.mc;

import com.google.gson.JsonObject;
import dev.pathtracer.core.render.AccelManager;
import dev.pathtracer.core.render.DynamicBlas;
import dev.pathtracer.core.vk.FrameRing;
import dev.pathtracer.core.vk.VkCtx;
import dev.pathtracer.mc.entity.EntityCapture;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

final class EntityGeometry implements AutoCloseable {
	private static final int[] MASKS = {
			AccelManager.MASK_CASTERS, AccelManager.MASK_NON_CASTERS, AccelManager.MASK_FIRST_PERSON_PLAYER
	};
	private final EntityMotion motion = new EntityMotion();
	private final EntityMotion playerMotion = new EntityMotion();
	private final AccelManager accel;
	private final DynamicBlas casters;
	private final DynamicBlas overlays;
	private final DynamicBlas playerModel;
	private final DynamicBlas[] layers;

	EntityGeometry(VkCtx ctx, FrameRing ring, AccelManager accel) {
		this.accel = accel;
		casters = new DynamicBlas(ctx, ring, accel.indexBuffer(), AccelManager.MAX_QUADS);
		overlays = new DynamicBlas(ctx, ring, accel.indexBuffer(), AccelManager.MAX_QUADS);
		playerModel = new DynamicBlas(ctx, ring, accel.indexBuffer(), AccelManager.MAX_QUADS);
		layers = new DynamicBlas[]{casters, overlays, playerModel};
	}

	void prepareCapacity() {
		casters.prepareCapacity(1024);
		overlays.prepareCapacity(256);
		playerModel.prepareCapacity(256);
	}

	void upload(VkCommandBuffer cb, int slot, EntityCapture capture, boolean enabled, boolean reconstruction, int ax, int ay, int az) {
		if (!enabled || !reconstruction || capture.casters.count() == 0) motion.clear();
		if (!enabled || !reconstruction || capture.playerModel.count() == 0) playerMotion.clear();

		if (!enabled) {
			for (DynamicBlas layer : layers) {
				layer.build(cb, slot, 0);
			}

			return;
		}

		uploadLayer(cb, slot, casters, capture.casters, capture, reconstruction ? motion : null, ax, ay, az);
		uploadLayer(cb, slot, overlays, capture.nonCasters, capture, null, ax, ay, az);
		uploadLayer(cb, slot, playerModel, capture.playerModel, capture, reconstruction ? playerMotion : null, ax, ay, az);
	}

	long buildTlas(VkCommandBuffer cb, int slot, int ax, int ay, int az) {
		return accel.buildTlas(cb, slot, ax, ay, az, layers, MASKS);
	}

	long memoryBytes() {
		return casters.memoryBytes() + overlays.memoryBytes() + playerModel.memoryBytes();
	}

	void addCounts(JsonObject stats) {
		stats.addProperty("entity_quads", casters.quadCount);
		stats.addProperty("player_shadow_quads", playerModel.quadCount);
		stats.addProperty("overlay_quads", overlays.quadCount);
	}

	private static void uploadLayer(VkCommandBuffer cb, int slot, DynamicBlas blas, EntityCapture.Quads q, EntityCapture capture,
			EntityMotion motion, int ax, int ay, int az) {
		int n = Math.min(q.count(), AccelManager.MAX_QUADS);

		if (n == 0) {
			blas.build(cb, slot, 0);
			return;
		}

		long p = blas.map(slot, n);
		float ox = (float) (capture.camX() - ax), oy = (float) (capture.camY() - ay), oz = (float) (capture.camZ() - az);
		float[] pos = q.pos.elements();

		for (int i = 0, m = n * 12; i < m; i += 3, p += 12) {
			MemoryUtil.memPutFloat(p, pos[i] + ox);
			MemoryUtil.memPutFloat(p + 4, pos[i + 1] + oy);
			MemoryUtil.memPutFloat(p + 8, pos[i + 2] + oz);
		}

		MemoryUtil.memFloatBuffer(p, n * 8).put(q.uv.elements(), 0, n * 8);
		p += (long) n * 32;
		MemoryUtil.memIntBuffer(p, n * 2).put(q.info.elements(), 0, n * 2);
		if (motion != null) motion.upload(capture, q, n, p + (long) n * 8);

		blas.build(cb, slot, n);
	}

	@Override
	public void close() {
		for (DynamicBlas layer : layers) {
			layer.close();
		}
	}
}
