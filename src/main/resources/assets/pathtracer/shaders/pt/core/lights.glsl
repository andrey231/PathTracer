uint diffuseHash(uint x) {
	x ^= x >> 16;
	x *= 0x7feb352du;
	x ^= x >> 15;
	x *= 0x846ca68bu;
	return x ^ (x >> 16);
}

float randomLight(inout uint rng) {
	rng = diffuseHash(rng + 0x9e3779b9u);
	return float(rng >> 8) * (1.0 / 16777216.0);
}

uvec4 lightCell(vec3 pos) {
	ivec3 cell = ivec3(floor(pos / 16.0)) - pt.gridOrigin.xyz;
	if (any(lessThan(cell, ivec3(0))) || any(greaterThanEqual(cell, pt.gridDims.xyz))) return uvec4(0);
	uint i = uint((cell.z * pt.gridDims.y + cell.y) * pt.gridDims.x + cell.x);
	return Cells(pt.gridCellsAddr).c[i];
}

vec3 lightResponse(PtSurface s, vec3 ng, vec3 wi, vec3 wo, bool diffuseOnly) {
	if (!diffuseOnly) return pt_brdf(s, ng, wi, wo);
	return s.albedo * (1.0 - s.metallic) * (1.0 - s.f0) * s.ao * (max(dot(s.normal, wi), 0.0) / PT_PI);
}

bool blockLightOutsideRange(PtLight light, float distanceSquared) {
#ifdef PT_BLOCK_LIGHT_BOUNDED_RANGE
	float range = light.level + 1.0;
	return distanceSquared >= range * range;
#else
	return false;
#endif
}

uint rrProfile = 0u;

vec3 evaluateBlockLight(PtLight light, PtSurface surface, vec3 ng, vec3 pos, vec3 wo, bool diffuseOnly) {
	vec3 toLight = light.pos - pos;
	float distanceSquared = dot(toLight, toLight);
	if (dot(ng, toLight) <= 0.0 || blockLightOutsideRange(light, distanceSquared)) return vec3(0);

	float distance = sqrt(distanceSquared);
	vec3 wi = toLight / max(distance, 1e-4);
	vec3 irradiance = pt_block_light(light.color, light.level, distance);
	if (maxc(irradiance) < 1e-5) return vec3(0);
	vec3 contribution = lightResponse(surface, ng, wi, wo, diffuseOnly) * irradiance;
	if (maxc(contribution) < 1e-6) return vec3(0);
	vec3 lo = floor(light.pos) - 0.001, hi = floor(light.pos) + 1.001;
	if ((rrProfile & 2u) != 0u) return contribution;
	return contribution * shadowTransmission(pos + ng * 0.002, wi, distance, true, lo, hi);
}

vec3 entityLighting(PtSurface s, vec3 ng, vec3 pos, vec3 dir, bool diffuseOnly) {
	if (pt.dynamicLightCount == 0u) return vec3(0);
	vec3 total = vec3(0);
	Lights sources = Lights(pt.dynamicLightsAddr);
	EntityBuckets buckets = EntityBuckets(pt.dynamicLightsAddr + uint64_t(pt.dynamicLightCount) * 32u);
	uvec3 cell = uvec3(ivec3(floor(pos / 16.0))) & 7u;
	uint node = buckets.entries[cell.x | (cell.y << 3u) | (cell.z << 6u)];
	while (node != 0u) {
		uint i = buckets.entries[node];
		node = buckets.entries[node + 1u];
		PtLight light = sources.l[i];
		vec3 delta = light.pos - pos;
		float distance = length(delta);
		if (dot(ng, delta) <= 0.0 || distance >= light.level + 1.0) continue;
		vec3 wi = delta / max(0.001, distance);
		vec3 value = lightResponse(s, ng, wi, -dir, diffuseOnly) * pt_block_light(light.color, light.level, distance);
		if (maxc(value) < 1e-6) continue;
		total += value * shadowTransmission(pos + ng * 0.002, wi, distance, true, light.pos - 0.55, light.pos + 0.55);
	}
	return total;
}
