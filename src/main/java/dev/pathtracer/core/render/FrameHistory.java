package dev.pathtracer.core.render;

import org.joml.Matrix4f;

final class FrameHistory {
	private final Matrix4f projection = new Matrix4f();
	private final Matrix4f inverseProjection = new Matrix4f();
	private double x, y, z;
	private float time;
	private int lightRevision;
	private boolean valid;

	boolean valid() {
		return valid;
	}

	void reset() {
		valid = false;
	}

	void commit(FrameParams frame, int revision) {
		frame.invViewProj.invert(projection);
		inverseProjection.set(frame.invViewProj);
		x = frame.camX;
		y = frame.camY;
		z = frame.camZ;
		time = frame.timeSeconds;
		lightRevision = revision;
		valid = true;
	}

	float deltaMs(FrameParams frame) {
		return Math.clamp((frame.timeSeconds - time) * 1000.0f, 0.1f, 1000.0f);
	}

	boolean cameraCut(FrameParams frame) {
		double dx = frame.camX - x;
		double dy = frame.camY - y;
		double dz = frame.camZ - z;
		return dx * dx + dy * dy + dz * dz >= 256.0;
	}

	void write(FrameUniforms u, FrameParams frame, int revision) {
		float dx = (float) (frame.camX - x);
		float dy = (float) (frame.camY - y);
		float dz = (float) (frame.camZ - z);
		boolean reuse = valid && lightRevision == revision && Math.abs(frame.timeSeconds - time) < 0.5f
				&& dx * dx + dy * dy + dz * dz < 256;

		u.previousProjection(projection);
		u.previousInverseProjection(inverseProjection);
		u.previousCamera(dx, dy, dz, reuse ? 1 : 0);
	}
}
