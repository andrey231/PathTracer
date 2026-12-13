package dev.pathtracer.core.render;

import org.joml.Vector3f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

public final class VanillaStars {
	private static final int COLUMNS = 128, ROWS = 64;
	private static int[] words;

	private VanillaStars() {}

	static int[] words() {
		return words;
	}

	public static void capture(ByteBuffer vertices) {
		ByteBuffer data = vertices.duplicate().order(ByteOrder.nativeOrder());
		List<List<int[]>> bins = new ArrayList<>(COLUMNS * ROWS);
		for (int i = 0; i < COLUMNS * ROWS; i++) bins.add(new ArrayList<>());
		int entries = 0;
		for (int i = data.position(); i + 48 <= data.limit(); i += 48) {
			Vector3f origin = vertex(data, i);
			Vector3f a = vertex(data, i + 12);
			Vector3f b = vertex(data, i + 36);
			Vector3f center = new Vector3f(a).add(b).normalize();
			a.sub(origin);
			b.sub(origin);
			int[] quad = {bits(origin.x), bits(origin.y), bits(origin.z),
					bits(a.x), bits(a.y), bits(a.z), bits(b.x), bits(b.y), bits(b.z)};
			double latitude = Math.asin(Math.clamp(center.y, -1.0, 1.0));
			int x = (int) ((Math.atan2(center.z, center.x) / (2 * Math.PI) + 0.5) * COLUMNS);
			int y = (int) ((latitude / Math.PI + 0.5) * ROWS);
			int spread = Math.min(COLUMNS / 2, 1 + (int) Math.ceil(0.005 * COLUMNS
					/ (2 * Math.PI * Math.max(Math.cos(latitude) - 0.005, 0.001))));
			for (int row = Math.max(0, y - 1); row <= Math.min(ROWS - 1, y + 1); row++) {
				for (int column = x - spread; column <= Math.min(x + spread, x - spread + COLUMNS - 1); column++) {
					bins.get(row * COLUMNS + Math.floorMod(column, COLUMNS)).add(quad);
					entries++;
				}
			}
		}
		int offset = 2 * bins.size();
		int[] packed = new int[offset + entries * 9];
		for (int i = 0; i < bins.size(); i++) {
			List<int[]> bin = bins.get(i);
			packed[2 * i] = offset;
			packed[2 * i + 1] = bin.size();
			for (int[] quad : bin) {
				System.arraycopy(quad, 0, packed, offset, quad.length);
				offset += quad.length;
			}
		}
		words = packed;
	}

	private static Vector3f vertex(ByteBuffer data, int offset) {
		return new Vector3f(data.getFloat(offset), data.getFloat(offset + 4), data.getFloat(offset + 8));
	}

	private static int bits(float value) {
		return Float.floatToRawIntBits(value);
	}
}
