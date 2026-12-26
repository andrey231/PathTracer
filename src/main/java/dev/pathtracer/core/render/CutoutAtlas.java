package dev.pathtracer.core.render;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import java.util.ArrayList;
import java.util.List;

public final class CutoutAtlas {
	static final int LEVEL = 4;
	private static final int GRID = 1 << LEVEL;
	static final int BYTES = GRID * GRID / 8;
	private static final int[] ORDER = order();
	private final Long2IntOpenHashMap diagonals = new Long2IntOpenHashMap();
	final List<byte[]> triangles = new ArrayList<>();

	public CutoutAtlas() {
		diagonals.defaultReturnValue(-1);
	}

	public void add(int u0, int v0, int u1, int v1, boolean[] opaque) {
		if (triangles.size() >= 8192) return;

		for (int flip = 0; flip < 4; flip++) {
			boolean reverseX = (flip & 1) != 0;
			boolean reverseY = (flip & 2) != 0;
			int a = (reverseX ? u1 : u0) | (reverseY ? v1 : v0) << 16;
			int c = (reverseX ? u0 : u1) | (reverseY ? v0 : v1) << 16;
			diagonals.put(diagonal(a, c), triangles.size());

			for (int rotation = 0; rotation < 2; rotation++) {
				for (int half = 0; half < 2; half++) {
					triangles.add(encode(opaque, reverseX, reverseY, rotation != 0, half != 0));
				}
			}
		}
	}

	int lookup(int a, int b, int c, int d) {
		int base = diagonals.get(diagonal(a, c));
		if (base < 0) return -1;
		int horizontal = (c & 65535) | (a & ~65535);
		int vertical = (a & 65535) | (c & ~65535);
		if (b == horizontal && d == vertical) return base;
		return b == vertical && d == horizontal ? base + 2 : -1;
	}

	private static long diagonal(int a, int c) {
		return (long) a << 32 | Integer.toUnsignedLong(c);
	}

	private static byte[] encode(boolean[] opaque, boolean reverseX, boolean reverseY, boolean swap, boolean second) {
		byte[] data = new byte[BYTES];

		for (int i = 0; i < ORDER.length; i++) {
			int u = ORDER[i] & 255;
			int v = ORDER[i] >> 8 & 255;
			int sum = u + v + (ORDER[i] >>> 16);
			int x = second ? u : sum;
			int y = second ? sum : v;
			int s = swap ? y : x;
			int t = swap ? x : y;
			if (reverseX) s = GRID - 1 - s;
			if (reverseY) t = GRID - 1 - t;
			if (opaque[t * GRID + s]) data[i >> 3] |= (byte) (1 << (i & 7));
		}

		return data;
	}

	private static int[] order() {
		int[] result = new int[GRID * GRID];

		for (int u = 0; u < GRID; u++) {
			for (int v = 0; v < GRID - u; v++) {
				for (int upper = 0; upper <= 1 && u + v + upper < GRID; upper++) {
					int even = (u ^ (u + v + upper)) & (GRID - 1);
					int turn = (u ^ v) & even;
					int parity = turn;

					for (int step = 1; step < LEVEL; step *= 2) {
						parity ^= parity >>> step;
					}

					int odd = ((parity ^ u) & ~even) | turn;
					int index = Integer.expand(even, 0x55555555) | Integer.expand(odd, 0xaaaaaaaa);
					result[index] = u | v << 8 | upper << 16;
				}
			}
		}

		return result;
	}
}
