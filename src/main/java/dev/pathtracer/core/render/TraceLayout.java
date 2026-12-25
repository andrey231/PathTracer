package dev.pathtracer.core.render;

final class TraceLayout {
	static final int TRACE_PRIMARY = 0, GATHER_DIFFUSE = 1, RESOLVE = 2, DIRECT_ONLY = 3;
	static final int UPDATE_CACHE = 4, GATHER_SPECULAR = 5, FILTER_DIFFUSE = 6, FILTER_SPECULAR = 7;
	static final int RR_INPUT = 8, RR_RESOLVE = 9, INTEGRATE_FOG = 10;
	static final int RR_GATHER = 11, RR_UPSAMPLE = 12, TRAIN_RR_CACHE = 13;
	static final int RR_CACHE_INPUT = 14, RR_CACHE_MISSES = 15;

	static final int FRAME_WORLD_CACHE = 1;
	static final int FRAME_SAMPLE_GI_LIGHTS = 2;
	static final int FRAME_SPECULAR_GI = 4;
	static final int FRAME_DIFFUSE_GI = 8;
	static final int FRAME_GI_DENOISE = 16;
	static final int FRAME_SECOND_BOUNCE = 32;
	static final int FRAME_RR_CACHE = 4096;
	static final int FRAME_ISOLATE_MISSES = 8192;
	static final int FRAME_UPSCALING = 16384;
	static final int FRAME_HISTORY_VALID = 32768;
	static final int FRAME_RR_MOTION = 65536;

	private TraceLayout() {}
}
