package dev.pathtracer.core.world;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

public final class SectionMeshData implements AutoCloseable {
	public static final int POS_BYTES = 4 * 3 * 4;
	public static final int UV_BYTES = 4 * 4;
	public static final int FLOAT_UV_BYTES = 4 * 2 * Float.BYTES;
	public static final int INFO_BYTES = 2 * 4;
	public static final int QUAD_BYTES = POS_BYTES + UV_BYTES + INFO_BYTES;

	public final int sectionX, sectionY, sectionZ;
	public final int quadCount, cutoutBase, translucentBase;
	public final ByteBuffer data;
	public final int[] lights;

	public SectionMeshData(int sx, int sy, int sz, int quadCount, int cutoutBase, int translucentBase, ByteBuffer data, int[] lights) {
		this.sectionX = sx;
		this.sectionY = sy;
		this.sectionZ = sz;
		this.quadCount = quadCount;
		this.cutoutBase = cutoutBase;
		this.translucentBase = translucentBase;
		this.data = data;
		this.lights = lights;
	}

	public boolean isEmpty() {
		return quadCount == 0;
	}

	@Override
	public void close() {
		if (data != null) MemoryUtil.memFree(data);
	}
}
