package dev.pathtracer.core.render;

import static dev.pathtracer.core.render.TraceLayout.*;

final class FrameUniformWriter {
	static final int FOG_TILE = 12;
	static final int FOG_SLICES = 32;

	private FrameUniformWriter() {}

	static void scene(FrameUniforms u, FrameParams f, int ax, int ay, int az, int index) {
		u.invViewProj(f.invViewProj);
		u.camPos((float) (f.camX - ax), (float) (f.camY - ay), (float) (f.camZ - az), f.thunder);
		u.sunDir(f.sunDir.x, f.sunDir.y, f.sunDir.z, f.celestial);
		u.moonDir(f.moonDir.x, f.moonDir.y, f.moonDir.z, f.moonBrightness * f.celestial);
		u.skyColor(f.skyColor.x, f.skyColor.y, f.skyColor.z, f.rainBrightness);
		u.sunsetColor(f.sunsetColor.x, f.sunsetColor.y, f.sunsetColor.z, f.sunsetColor.w);
		u.params(f.timeSeconds, index, f.dimension, f.starBrightness);
		u.sunUv(f.sunUv.x, f.sunUv.y, f.sunUv.z, f.sunUv.w);
		u.renderOptions(f.sunTexture, f.weather ? 1 : 0, f.diffuseRays, 1);
		u.skyLightScale(2.0f);
		u.underwater(f.underwater ? 1 : 0);
		u.starAngle(f.starAngle);
		u.waterFogStart(f.waterFogStart);
		u.moonUv(f.moonUv.x, f.moonUv.y, f.moonUv.z, f.moonUv.w);
		u.waterFog(f.waterFogColor.x, f.waterFogColor.y, f.waterFogColor.z, f.waterFogEnd);
		u.waterWaveAnchor(Math.floorMod(ax, 64), Math.floorMod(az, 64));
		u.cameraAltitude((float) f.camY);
		u.fogLayout(FOG_TILE | (FOG_SLICES << 16));
		u.endFlashUv(f.endFlashUv.x, f.endFlashUv.y, f.endFlashUv.z, f.endFlashUv.w);
		u.endFlashSky(f.endFlash.x, f.endFlash.y, f.endFlash.z, f.endSkyTexture);
		u.cloudA(f.cloudOffsetX, f.cloudOffsetZ, (float) (f.cloudBottomY - ay), f.cloudMode);
		u.cloudB(f.cloudColor.x, f.cloudColor.y, f.cloudColor.z, f.cloudRange);
	}

	static void grid(FrameUniforms u, LightGrid lights, int slot, int ax, int ay, int az, int distance) {
		u.gridOrigin(lights.originX(slot) - (ax >> 4), lights.originY(slot) - (ay >> 4), lights.originZ(slot) - (az >> 4), distance);
		u.gridDims(lights.dimX(slot), lights.dimY(slot), lights.dimZ(slot), lights.lightCount(slot));
		u.cellLightsAddr(lights.lightsAddress(slot));
		u.gridCellsAddr(lights.cellsAddress(slot));
		u.reservedGridAddr(0L);
	}

	static void sampling(FrameUniforms u, FrameParams f, DlssMode mode, int index, boolean cache, boolean rr, boolean historyValid) {
		int flags = (f.rrProfileMask & 63) << 6;
		if (cache) flags |= FRAME_WORLD_CACHE;
		if (f.sampleGiLights) flags |= FRAME_SAMPLE_GI_LIGHTS;
		if (f.specularGi) flags |= FRAME_SPECULAR_GI;
		if (f.diffuseGi) flags |= FRAME_DIFFUSE_GI;
		if (f.giDenoise) flags |= FRAME_GI_DENOISE;
		if (f.secondBounce) flags |= FRAME_SECOND_BOUNCE;
		if (rr && cache) flags |= FRAME_RR_CACHE;
		if ((f.rrProfileMask & 64) != 0) flags |= FRAME_ISOLATE_MISSES;
		if (mode != DlssMode.DLAA) flags |= FRAME_UPSCALING;
		if (historyValid) flags |= FRAME_HISTORY_VALID;
		if (rr) flags |= FRAME_RR_MOTION;

		u.resolution(mode.inputSize(f.width), mode.inputSize(f.height), f.hdr ? 1 : 0, flags);
		u.jitter(mode.jitter(index, 2), mode.jitter(index, 3), mode.jitter(index - 1, 2), mode.jitter(index - 1, 3));
	}
}
