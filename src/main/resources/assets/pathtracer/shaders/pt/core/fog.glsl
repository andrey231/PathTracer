#if PT_VOLUMETRIC_FOG
layout(buffer_reference, scalar, buffer_reference_align = 8) buffer FogVolume { uvec2 cells[]; };

vec3 fogVisibility(vec3 pos, vec3 target) {
	vec3 delta = target - pos;
	float d = length(delta);
	if (d <= 0.5) return vec3(1);
	vec3 lo = floor(target);
	return shadowTransmission(pos, delta / d, d, true, lo - 0.001, lo + 1.001);
}

vec3 fogLocalLight(vec3 pos) {
	uvec4 cell = lightCell(pos);
	float best = 0.0;
	vec3 value = vec3(0);
	vec3 target = vec3(0);
	float second = 0.0;
	vec3 otherValue = vec3(0);
	vec3 otherTarget = vec3(0);
	bool nether = pt.params.z == 1.0;
	for (uint i = 0u; i < min(cell.y, uint(PT_MAX_LIGHTS_PER_PIXEL)); ++i) {
		PtLight light = directCandidate(cell, i, pos);
		vec3 delta = light.pos - pos;
		float d2 = dot(delta, delta);
		if (d2 > 64.0 || blockLightOutsideRange(light, d2)) continue;
		vec3 energy = pt_block_light(light.color, light.level, sqrt(d2));
		if (nether) energy *= 1.0 - smoothstep(16.0, 64.0, d2);
		float weight = pt_luminance(energy);
		if (weight > best) {
			second = best;
			otherValue = value;
			otherTarget = target;
			best = weight;
			value = energy;
			target = light.pos;
		} else if (nether && weight > second) {
			second = weight;
			otherValue = energy;
			otherTarget = light.pos;
		}
	}
	if (best < (nether ? 0.001 : 0.025)) return vec3(0);
	value *= fogVisibility(pos, target);
	if (!nether) return value;
	if (second > best * 0.25) {
		float blend = 0.5 * smoothstep(0.25, 1.0, second / best);
		value = mix(value, otherValue * fogVisibility(pos, otherTarget), blend);
	}
	value *= smoothstep(0.001, 0.035, best);
	return value;
}

ivec2 fogGridSize() {
	int tile = int(pt.fogLayout & 65535u);
	return (ivec2(pt.resolution.xy) + tile - 1) / tile;
}

float fogLogRange() {
#ifdef PT_FULL_RANGE_FOG
	return log2(1.0 + max(float(pt.gridOrigin.w), 32.0));
#else
	return 7.0;
#endif
}

void integrateFog(ivec2 cell) {
	ivec2 size = fogGridSize();
	if (any(greaterThanEqual(cell, size))) return;
	int slices = int(pt.fogLayout >> 16);
	float tile = float(pt.fogLayout & 65535u);
	vec2 ndc = (vec2(cell) + 0.5) * tile / vec2(pt.resolution.xy) * 2.0 - 1.0;
	vec3 dir = normalize((pt.invViewProj * vec4(ndc, 0.5, 1.0)).xyz);
	vec3 sun = pt_sun_irradiance();
	vec3 moon = pt_moon_irradiance();
	bool solar = pt_luminance(sun) >= pt_luminance(moon);
	vec3 axis = normalize(solar ? pt.sunDir.xyz : pt.moonDir.xyz);
	vec3 energy = solar ? sun : moon;
	FogVolume volume = FogVolume(pt.fogAddress);
	float visibleDepth = 8192.0;
	Hit boundary;
	float shaftRange = 0.0;
#ifdef PT_SUN_SHAFT_RANGE
	if (solar && maxc(sun) > 0.0001) shaftRange = PT_SUN_SHAFT_RANGE;
#endif
	float cone = 0.0;
	if (shaftRange > 0.0) {
		vec3 adjacent = normalize((pt.invViewProj * vec4(ndc + vec2(2.0 * tile / float(pt.resolution.x), 0.0), 0.5, 1.0)).xyz);
		cone = length(adjacent - dir);
		rayQueryEXT rq;
		rayQueryInitializeEXT(rq, pt_scene, gl_RayFlagsNoneEXT, MASK_TERRAIN, pt.camPos.xyz, 0.0, dir, shaftRange);
		while (rayQueryProceedEXT(rq)) {}
		if (rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
			visibleDepth = max(0.0, rayQueryGetIntersectionTEXT(rq, true) - 0.002);
		}
	} else if (pt.params.z == 1.0 && traceSegment(pt.camPos.xyz, dir, true, 48.0, gl_RayFlagsNoneEXT, boundary)) {
		visibleDepth = max(0.0, boundary.t - 0.002);
	}
	vec3 scatter = vec3(0);
	float transmission = 1.0;
	float start = 0.0;
	for (int z = 0; z < slices; ++z) {
		float end = exp2(float(z + 1) * (fogLogRange() / float(slices))) - 1.0;
		float mid = (start + end) * 0.5;
		vec3 pos = pt.camPos.xyz + dir * mid;
		vec3 incident = vec3(0);
		if (mid < shaftRange) {
			float span = min(end, visibleDepth) - start;
			if (span > 0.0) {
				int taps = clamp(int(ceil(span * 2.0)), 2, 6);
				shadowPixelFootprint = clamp(cone * mid, 0.125, 0.38);
				for (int i = 0; i < taps; ++i) {
					float t = start + (float(i) + 0.5) * span / float(taps);
					incident += shadowTransmission(pt.camPos.xyz + dir * t, axis, 8192.0, false, vec3(0), vec3(0));
				}
				shadowPixelFootprint = 0.0;
				incident *= energy / float(taps);
			}
		} else if (maxc(energy) > 0.0001) {
			incident = energy * shadowTransmission(pos, axis, 8192.0, false, vec3(0), vec3(0));
		}
		vec3 local = vec3(0);
		if (pt.params.z == 1.0) {
			float span = min(end, min(48.0, visibleDepth)) - start;
			if (span > 0.0) {
				int taps = clamp(int(ceil((end - start) * 1.5)), 1, 16);
				for (int i = 0; i < taps; ++i) {
					float t = start + (float(i) + 0.5) * span / float(taps);
					local += fogLocalLight(pt.camPos.xyz + dir * t) * (1.0 - smoothstep(38.0, 48.0, t));
				}
				local *= span / ((end - start) * float(taps));
			}
		} else if (mid < min(48.0, visibleDepth)) {
			local = fogLocalLight(pos);
		}
#ifdef PT_FULL_RANGE_FOG
		vec4 medium = pt_fog_medium(pt.cameraAltitude + dir.y * mid, mid, dot(dir, axis), incident, local, dir);
#else
		vec4 medium = pt_fog_medium(pt.cameraAltitude + dir.y * mid, mid, dot(dir, axis), incident, local);
#endif
		float stepT = exp(-max(medium.a, 0.0) * (end - start));
		scatter += transmission * (1.0 - stepT) * medium.rgb;
		transmission *= stepT;
		int index = (z * size.y + cell.y) * size.x + cell.x;
		volume.cells[index] = uvec2(packHalf2x16(scatter.rg), packHalf2x16(vec2(scatter.b, 1.0 - transmission)));
		start = end;
	}
}

vec4 fogCell(ivec2 cell, int z, ivec2 size) {
	if (z < 0) return vec4(0);
	cell = clamp(cell, ivec2(0), size - 1);
	uvec2 v = FogVolume(pt.fogAddress).cells[(z * size.y + cell.y) * size.x + cell.x];
	return vec4(unpackHalf2x16(v.x), unpackHalf2x16(v.y));
}

vec4 fogPlane(ivec2 cell, vec2 f, int z, ivec2 size) {
	vec4 a = mix(fogCell(cell, z, size), fogCell(cell + ivec2(1, 0), z, size), f.x);
	vec4 b = mix(fogCell(cell + ivec2(0, 1), z, size), fogCell(cell + ivec2(1), z, size), f.x);
	return mix(a, b, f.y);
}

vec3 fogWeights(float t) {
	float a = 0.5 - t;
	float b = 0.5 + t;
	return vec3(0.5 * a * a, 0.75 - t * t, 0.5 * b * b);
}

vec4 sampleFog(float depth, vec2 sampleCenter) {
	ivec2 size = fogGridSize();
	vec2 uv = sampleCenter / float(pt.fogLayout & 65535u) - 0.5;
	ivec2 cell = ivec2(floor(uv));
	int slices = int(pt.fogLayout >> 16);
	float layer = min(log2(1.0 + depth) / fogLogRange(), 1.0) * float(slices);
	int z = min(int(layer), slices - 1);
	bool smoothFog = pt.params.z == 1.0;
#ifdef PT_SUN_SHAFT_RANGE
	smoothFog = smoothFog || PT_SUN_SHAFT_RANGE > 0.0;
#endif
	if (smoothFog) {
		ivec2 center = ivec2(floor(uv + 0.5));
		vec2 f = uv - vec2(center);
		vec3 wx = fogWeights(f.x);
		vec3 wy = fogWeights(f.y);
		vec4 sum = vec4(0);
		for (int y = 0; y < 3; ++y) {
			for (int x = 0; x < 3; ++x) {
				ivec2 c = center + ivec2(x, y) - 1;
				sum += wx[x] * wy[y] * mix(fogCell(c, z - 1, size), fogCell(c, z, size), layer - float(z));
			}
		}
		return sum;
	}
	return mix(fogPlane(cell, fract(uv), z - 1, size), fogPlane(cell, fract(uv), z, size), layer - float(z));
}
#endif
