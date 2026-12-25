bool clearSkySample(SurfacePixel surface) {
	return surface.directDepth.a == 0.0 && surface.guides.z == 1u;
}

bool clearSkyFootprint(ivec2 coord, ivec2 size) {
	for (int y = -1; y <= 1; ++y) {
		for (int x = -1; x <= 1; ++x) {
			ivec2 p = clamp(coord + ivec2(x, y), ivec2(0), size - 1);
			if (!clearSkySample(SurfacePixels(pt.surfacesAddr).pixels[pixelIndex(p, size.x)])) return false;
		}
	}
	return true;
}

vec3 outputSky(vec2 uv, ivec2 size) {
	vec4 ray = pt.invViewProj * vec4(uv * 2.0 - 1.0, 0.5, 1.0);
	vec3 dir = normalize(ray.xyz / ray.w);
	vec3 color = pt_sky(dir);
	float distanceToSky = 8192.0;
	if (pt.cloudA.w > 0.0 && (pt.cloudA.z - pt.camPos.y) * dir.y >= -4.0) {
		vec3 sum = vec3(0);
		float nearest = distanceToSky;
		for (int i = 0; i < 4; ++i) {
			vec2 offset = vec2(i & 1, i >> 1) - 0.5;
			vec4 subRay = ray + pt.invViewProj * vec4(offset / vec2(size), 0.0, 0.0);
			vec3 normal, cloud;
			float t;
			if (traceClouds(pt.camPos.xyz, normalize(subRay.xyz / subRay.w), 8192.0, t, normal, cloud)) {
				sum += pt_cloud(normal, cloud * pt.cloudB.rgb);
				nearest = min(nearest, t);
			} else sum += color;
		}
		color = sum * 0.25;
		distanceToSky = nearest;
	}
#if PT_VOLUMETRIC_FOG
	if (pt.fogAddress != uint64_t(0)) {
		vec4 fog = sampleFog(distanceToSky, uv * vec2(pt.resolution.xy));
		color = color * (1.0 - clamp(fog.a, 0.0, 1.0)) + fog.rgb;
	}
#endif
	return color;
}

vec3 resolveDlssSky(ivec2 pixel, ivec2 size, vec3 color) {
	vec2 uv = (vec2(pixel) + 0.5) / vec2(size);
	ivec2 inputSize = ivec2(pt.resolution.xy);
	ivec2 coord = clamp(ivec2(uv * vec2(inputSize) - pt.jitter.xy), ivec2(0), inputSize - 1);
	SurfacePixel surface = SurfacePixels(pt.surfacesAddr).pixels[pixelIndex(coord, inputSize.x)];
	if (clearSkySample(surface) && clearSkyFootprint(coord, inputSize)) return outputSky(uv, size);
	return color;
}

void resolveOutput(ivec2 pixel, vec3 radiance) {
	pt_hdrInput = radiance;
	vec3 sdr = ptToneMapping ? pt_tonemap(radiance) : pt_linear_to_srgb(clamp(radiance, 0.0, 1.0));
	uint noise = diffuseHash(uint(pixelIndex(pixel, int(pt.resolution.x))));
	float dither = (float(noise >> 8u) * (1.0 / 16777216.0) - 0.5) / 255.0;
	imageStore(pt_output, pixel, vec4(clamp(sdr + dither, 0.0, 1.0), 1.0));
	if (pt.resolution.z != 0u) {
		vec3 coord = pt_lut_coord(pt_hdrInput, vec3(textureSize(pt_hdr_lut, 0)));
		imageStore(pt_precise_output, pixel, vec4(ptToneMapping
			? textureLod(pt_hdr_lut, coord, 0.0).rgb : max(radiance, vec3(0)), 1.0));
	} else {
		imageStore(pt_precise_output, pixel, vec4(sdr, 1.0));
	}
}
