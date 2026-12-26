vec3 waterScatterColor() {
	return pt_srgb_to_linear(pt.waterFog.rgb);
}

vec3 waterTransmission(float distance) {
	float start = max(pt.waterFogStart, 0.0);
	float end = max(pt.waterFog.w, start + 1.0);
	float clarity = 1.0 - smoothstep(start, end, distance);
	return max(vec3(0.0001), clarity * exp(-vec3(0.018, 0.011, 0.003) * min(distance, 24.0)));
}

vec3 applyWaterVolume(vec3 radiance, uint packedDistance) {
	if (packedDistance == 0u) return radiance;
	return mix(waterScatterColor(), radiance, waterTransmission(uintBitsToFloat(packedDistance)));
}

vec3 underwaterSkyFloor(PtSurface s, vec3 ng, uint flags, vec3 direct) {
	float skylight = float((flags >> 26) & 15u) / 15.0;
	float daylight = smoothstep(-0.15, 0.3, pt.sunDir.y) * mix(0.5, 1.0, pt.skyColor.w);
	float face = mix(0.62, 1.0, max(0.0, ng.y));
	vec3 floorLight = s.albedo * (1.0 - s.metallic) * s.ao * skylight * skylight
		* face * mix(0.025, 0.39, daylight) * vec3(0.67, 0.82, 1.0);
	float missing = max(0.0, pt_luminance(floorLight - direct));
	return direct + floorLight * (missing / max(pt_luminance(floorLight), 1e-5));
}

float waterInsideFresnel(float cosIncident) {
	const float eta = 1.333;
	float cosTransmittedSquared = 1.0 - eta * eta * (1.0 - cosIncident * cosIncident);
	if (cosTransmittedSquared <= 0.0) return 1.0;
	float cosTransmitted = sqrt(cosTransmittedSquared);
	float s = (eta * cosIncident - cosTransmitted) / (eta * cosIncident + cosTransmitted);
	float p = (cosIncident - eta * cosTransmitted) / (cosIncident + eta * cosTransmitted);
	return 0.5 * (s * s + p * p);
}

vec3 submergedRadiance(vec3 origin, vec3 direction, uint mask, float angle, float entry, vec3 fog, out vec3 transmission) {
	Hit h, glass;
	transmission = vec3(0);
	if (!traceSceneGeometry(origin, direction, mask, h, glass) || (hitInfo(h).y & MATERIAL_WATER) != 0u
			|| h.t >= (entry > 0.0 ? 20.0 : pt.waterFog.w)) return fog;
	vec3 normal;
	uint material;
	bool dynamicSurface;
	primaryPixelAngle = angle;
	PtSurface surface = readSurface(direction, h, normal, material, dynamicSurface);
	primaryPixelAngle = 0.0;
	vec3 pos = origin + direction * h.t;
	shadowPixelFootprint = angle * (entry + h.t) / sqrt(max(abs(dot(normal, direction)), 0.18));
	vec3 radiance = directLight(surface, normal, pos, direction, false, false, false, 0u, false)
		+ entityLighting(surface, normal, pos, direction, false);
	shadowPixelFootprint = 0.0;
	radiance = underwaterSkyFloor(surface, normal, hitInfo(h).y, radiance);
	if (glass.t > 0.0) radiance *= glassAlongRay(origin, direction, h.t);
	transmission = entry > 0.0 ? exp(-vec3(0.26, 0.135, 0.08) * h.t) * (1.0 - smoothstep(8.0, 20.0, h.t))
		: waterTransmission(h.t);
	return mix(fog, radiance, transmission);
}

vec3 particleLighting(uint flags) {
	float block = float(flags & 15u) / 15.0;
	float sky = float((flags >> 26) & 15u) / 15.0;
	vec3 light = vec3(0.012);
	if (pt.params.z == 2.0) {
		bool previous = pt_indirectSky;
		pt_indirectSky = true;
		light += 0.55 * pt_sky(vec3(0, 1, 0));
		pt_indirectSky = previous;
	} else if (sky > 0.0 && pt.sunDir.w > 0.0) {
		bool previous = pt_indirectSky;
		pt_indirectSky = true;
		vec3 ambient = pt_sky(vec3(0, 1, 0)) * ptSkyLightScale;
		pt_indirectSky = previous;
		vec3 direct = pt_sun_irradiance() + pt_moon_irradiance();
		light += sky * sky * (0.55 * ambient + 0.13 * sky * sky * direct);
	}
	if (block > 0.0) {
		light += block * block * pt_block_light(vec3(1.0, 0.63, 0.31), 15.0, 2.0) * 0.5;
	}
	return light;
}

vec3 shadeHit(vec3 origin, vec3 direction, Hit hit) {
	vec3 ng;
	uint key;
	bool dynamicSurface;
	PtSurface s = readSurface(direction, hit, ng, key, dynamicSurface);
	vec3 pos = origin + direction * hit.t;
	return directLight(s, ng, pos, direction, false, false, false, 0u, false) + entityLighting(s, ng, pos, direction, false);
}

vec3 aboveWaterRadiance(vec3 origin, vec3 direction, float angle) {
	Hit hit, glass;
	bool found = traceSceneGeometry(origin, direction, hit, glass);
	float depth = found ? hit.t : 8192.0;
	float cloudDepth;
	vec3 cloudNormal, cloudColor;
	vec3 color;
	if (traceClouds(origin, direction, depth, cloudDepth, cloudNormal, cloudColor)) {
		color = pt_cloud(cloudNormal, cloudColor * pt.cloudB.rgb);
		depth = cloudDepth;
	} else if (found) {
		primaryPixelAngle = angle;
		color = shadeHit(origin, direction, hit);
		primaryPixelAngle = 0.0;
	} else {
		color = pt_sky(direction);
	}
	return glass.t > 0.0 && glass.t < depth ? color * glassAlongRay(origin, direction, depth) : color;
}

vec3 waterRippleNormal(vec3 point, vec3 normal, float footprint) {

	vec2 xz = (point.xz + pt.waterWaveAnchor) * (2.0 * PT_PI / 64.0);
	float time = pt.params.x;
	vec2 slope = 0.012 * normalize(vec2(15, 9)) * cos(dot(xz, vec2(15, 9)) - time * 1.7)
		+ 0.0065 * normalize(vec2(-10, 22)) * cos(dot(xz, vec2(-10, 22)) + time * 2.2)
		+ 0.0035 * normalize(vec2(31, -17)) * cos(dot(xz, vec2(31, -17)) - time * 3.1);
	float strength = abs(normal.y) * (1.0 - smoothstep(0.18, 0.85, footprint));
	return normalize(normal + vec3(slope.x, 0.0, slope.y) * strength);
}

vec3 waterInterface(vec3 origin, vec3 direction, Hit water, float angle) {
	vec3 normal;
	uint material;
	bool dynamicSurface;
	readSurface(direction, water, normal, material, dynamicSurface);
	vec3 point = origin + direction * water.t;
	float fresnel = waterInsideFresnel(clamp(dot(normal, -direction), 0.0, 1.0));
	bool reflections = (pt.resolution.w & FRAME_SPECULAR_GI) != 0u;
	vec3 fog = waterScatterColor();
	vec3 color = fog;
	if (fresnel < 1.0 || !reflections) {
		vec3 transmitted = fresnel < 1.0 ? refract(direction, normal, 1.333) : direction;
		color = aboveWaterRadiance(point - normal * 0.002, transmitted, angle);

		vec3 absorption = exp(-vec3(0.055, 0.032, 0.018) * water.t);
		color = mix(fog, color, absorption);
	}
	if (reflections && fresnel > 0.0) {
		float footprint = angle * water.t / max(abs(dot(normal, direction)), 0.12);
		vec3 rippled = reflect(direction, waterRippleNormal(point, normal, footprint));
		vec3 reflectedDirection = dot(rippled, normal) > 0.001 ? rippled : reflect(direction, normal);
		vec3 transmission;
		vec3 reflected = submergedRadiance(point + normal * 0.002, reflectedDirection, MASK_REFLECTION, angle, 0.0, fog, transmission);
		color = mix(color, reflected, fresnel);
	}
	return color;
}
