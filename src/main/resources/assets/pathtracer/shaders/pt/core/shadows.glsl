float waterCaustics(vec2 point) {
	ivec2 size = textureSize(pt_caustics, 0);
	int frames = size.y / size.x;
	float time = mod(pt.params.x / 0.09, float(frames));
	ivec2 pixel = ivec2(fract((point + pt.waterWaveAnchor) * 0.25) * float(size.x));
	int frame = int(time);
	float a = texelFetch(pt_caustics, pixel + ivec2(0, frame * size.x), 0).r;
	float b = texelFetch(pt_caustics, pixel + ivec2(0, ((frame + 1) % frames) * size.x), 0).r;
	return 0.76 + 1.65 * mix(a, b, fract(time));
}

vec3 shadowTransmission(vec3 o, vec3 d, float tMax, bool useIgnore, vec3 ignoreMin, vec3 ignoreMax, bool sunlight) {
	rayQueryEXT rq;
	bool localLight = useIgnore;
	if ((tracePass == PASS_TRACE_PRIMARY || tracePass == PASS_RR_CACHE_MISSES) && useIgnore) {
		vec3 end = o + d * tMax;
		if (all(greaterThan(end, ignoreMin)) && all(lessThan(end, ignoreMax))) {
			vec3 nearFace = mix(ignoreMax, ignoreMin, greaterThan(d, vec3(0)));
			vec3 entry = (nearFace - o) / mix(d, vec3(1), equal(d, vec3(0)));
			entry = mix(entry, vec3(-1), equal(d, vec3(0)));
			tMax = max(entry.x, max(entry.y, entry.z));
			if (tMax <= 0.0) return vec3(1);
			useIgnore = false;
		}
	}
	uint flags = useIgnore ? gl_RayFlagsNoOpaqueEXT : gl_RayFlagsTerminateOnFirstHitEXT;
	uint mask = tracePass == PASS_INTEGRATE_FOG && !localLight ? MASK_TERRAIN : MASK_SHADOW;
	rayQueryInitializeEXT(rq, pt_scene, flags, mask, o, 0.0, d, tMax);
	vec3 transmission = vec3(1);
	float waterDistance = 8192.0;
	while (rayQueryProceedEXT(rq)) {
		if (useIgnore) {
			vec3 p = o + d * rayQueryGetIntersectionTEXT(rq, false);
			if (all(greaterThan(p, ignoreMin)) && all(lessThan(p, ignoreMax))) continue;
		}
		uvec2 info;
		float lod;
		float a = candidateAlpha(rq, localLight ? 0.0 : shadowPixelFootprint, info, lod);
		if (texId(info) == 0u && (info.y & TERRAIN_FLAME) != 0u) continue;

		if ((info.y & MATERIAL_NETHER_PORTAL) != 0u) return vec3(0);
		if ((info.y & MATERIAL_WATER) != 0u) {
			if (sunlight) waterDistance = min(waterDistance, rayQueryGetIntersectionTEXT(rq, false));
			continue;
		}
		if ((info.y & MATERIAL_GLASS) != 0u) {
			transmission *= glassFilter(info, a, true);
			if (max(max(transmission.r, transmission.g), transmission.b) < 0.001) return vec3(0);
			continue;
		}
		if (layerOf(info) == 1 && lod > 0.0) {
			float coverage = mix(step(PT_ALPHA_CUTOFF, a), a, smoothstep(0.0, 1.0, lod));
			transmission *= 1.0 - coverage;
			if (max(max(transmission.r, transmission.g), transmission.b) < 0.001) return vec3(0);
			continue;
		}
		if (layerOf(info) == 2 || a <= PT_ALPHA_CUTOFF) continue;
		rayQueryConfirmIntersectionEXT(rq);
		rayQueryTerminateEXT(rq);
	}
	if (rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT) return vec3(0);
	if (sunlight && waterDistance < 16.0 && d.y > 0.0 && tracePass == PASS_TRACE_PRIMARY) {
		float weight = smoothstep(0.0, 0.3, d.y) * (1.0 - smoothstep(3.0, 16.0, waterDistance))
			* (1.0 - smoothstep(0.025, 0.12, shadowPixelFootprint));
		transmission *= mix(1.0, waterCaustics(o.xz + d.xz * waterDistance), weight);
	}
	return transmission;
}

vec3 shadowTransmission(vec3 o, vec3 d, float tMax, bool useIgnore, vec3 ignoreMin, vec3 ignoreMax) {
	return shadowTransmission(o, d, tMax, useIgnore, ignoreMin, ignoreMax, false);
}

float maxc(vec3 v) { return max(v.x, max(v.y, v.z)); }
