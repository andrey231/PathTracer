package dev.pathtracer.mc;

import dev.pathtracer.mc.entity.EntityCapture;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import org.lwjgl.system.MemoryUtil;

final class EntityMotion {
	private static final int POSITION_FLOATS = 12;
	private static final int MAX_CANDIDATES = 32;
	private static final float MAX_DISTANCE_SQUARED = 2.25f;

	private static final class Frame {
		final Long2IntOpenHashMap heads = new Long2IntOpenHashMap();
		int[] next = new int[0];
		float[] positions = new float[0];
		double x, y, z;

		void begin(EntityCapture capture, EntityCapture.Quads quads, int count) {
			heads.clear();
			x = capture.camX();
			y = capture.camY();
			z = capture.camZ();

			if (count > next.length) {
				int capacity = Math.max(count, next.length * 2);
				next = new int[capacity];
				positions = new float[capacity * POSITION_FLOATS];
			}

			System.arraycopy(quads.pos.elements(), 0, positions, 0, count * POSITION_FLOATS);
		}
	}

	private Frame previous = new Frame();
	private Frame current = new Frame();

	void clear() {
		previous.heads.clear();
	}

	void upload(EntityCapture capture, EntityCapture.Quads quads, int count, long address) {
		current.begin(capture, quads, count);
		float dx = (float) (current.x - previous.x);
		float dy = (float) (current.y - previous.y);
		float dz = (float) (current.z - previous.z);
		var output = MemoryUtil.memFloatBuffer(address, count * POSITION_FLOATS);

		for (int quad = 0; quad < count; quad++) {
			long key = faceKey(capture, quads, quad);
			int start = quad * POSITION_FLOATS;
			int match = match(key, start, dx, dy, dz);

			if (match >= 0) {
				output.put(previous.positions, match, POSITION_FLOATS);
			} else {
				for (int i = start; i < start + POSITION_FLOATS; i += 3) {
					output.put(current.positions[i] + dx);
					output.put(current.positions[i + 1] + dy);
					output.put(current.positions[i + 2] + dz);
				}
			}

			current.next[quad] = current.heads.put(key, quad + 1);
		}

		Frame swap = previous;
		previous = current;
		current = swap;
	}

	private int match(long key, int start, float dx, float dy, float dz) {
		int best = -1;
		float distance = MAX_DISTANCE_SQUARED;
		int remaining = MAX_CANDIDATES;
		int node = previous.heads.get(key);

		while (node != 0 && remaining-- > 0) {
			int index = (node - 1) * POSITION_FLOATS;
			node = previous.next[node - 1];
			float sum = 0;

			for (int v = 0; v < POSITION_FLOATS; v += 3) {
				float x = current.positions[start + v] + dx - previous.positions[index + v];
				float y = current.positions[start + v + 1] + dy - previous.positions[index + v + 1];
				float z = current.positions[start + v + 2] + dz - previous.positions[index + v + 2];
				sum += x * x + y * y + z * z;
			}

			if (sum < distance * 4) {
				distance = sum * 0.25f;
				best = index;
				if (distance < 1.0e-9f) break;
			}
		}

		return best;
	}

	private static long faceKey(EntityCapture capture, EntityCapture.Quads quads, int quad) {
		int texture = (quads.info.getInt(quad * 2 + 1) >>> 8) & 0xFFF;
		long view = texture == 0 ? 0 : capture.textureViews.getLong((texture - 1) * 3);
		float[] uv = quads.uv.elements();
		int start = quad * 8;
		long hash = view;

		for (int i = start; i < start + 8; i++) {
			hash = hash * 0x100000001b3L ^ Float.floatToIntBits(uv[i]);
		}

		return hash;
	}
}
