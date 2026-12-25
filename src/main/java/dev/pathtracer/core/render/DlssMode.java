package dev.pathtracer.core.render;

public enum DlssMode {
	DLAA(Ngx.QUALITY_DLAA, 1.0f),
	QUALITY(2, 2.0f / 3.0f),
	BALANCED(1, 0.58f),
	PERFORMANCE(0, 0.5f);

	final int quality;
	private final float scale;
	private final int phases;

	DlssMode(int quality, float scale) {
		this.quality = quality;
		this.scale = scale;
		phases = Math.round(8 / (scale * scale));
	}

	int inputSize(int output) {
		return Math.max(1, Math.round(output * scale));
	}

	float jitter(int frame, int base) {
		if (this == DLAA) return 0;

		float offset = -0.5f;
		float weight = 1;

		for (int i = Math.floorMod(frame, phases) + 1; i > 0; i /= base) {
			weight /= base;
			offset += weight * (i % base);
		}

		return offset;
	}
}
