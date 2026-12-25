layout(buffer_reference, std430) buffer DirectHistory { uvec4 pixels[]; };

struct DirectReservoir {
	uint index;
	float target;
	float sum;
	uint mass;
};

PtLight directCandidate(uvec4 cell, uint index, vec3 pos) {
	uvec2 data = CellLights(pt.cellLightsAddr).packedLights[cell.x + index];
	uvec3 offset = uvec3(data.x, data.x >> 6u, data.x >> 12u) & 63u;
	vec3 center = floor(pos / 16.0) * 16.0 + vec3(offset) - 15.5;
	vec3 color = unpackUnorm4x8(data.y).bgr;
	return PtLight(center, float(data.x >> 18u), color, 0.0);
}

float directTarget(PtLight light, vec3 pos, vec3 ng, vec3 normal) {
	vec3 delta = light.pos - pos;
	float d2 = dot(delta, delta);
	if (dot(ng, delta) <= 0.0 || blockLightOutsideRange(light, d2)) return 0.00001;
	float d = sqrt(d2);
	float cosine = max(0.03, dot(normal, delta) / max(d, 0.0001));
	return max(0.00001, pt_luminance(pt_block_light(light.color, light.level, d)) * cosine);
}

void streamDirect(inout DirectReservoir r, uint index, float target, float weight, uint mass, inout uint rng) {
	r.sum += weight;
	r.mass += mass;
	if (randomLight(rng) * r.sum < weight) {
		r.index = index;
		r.target = target;
	}
}

float directWeight(DirectReservoir r) {
	return r.sum / (float(r.mass) * r.target);
}

void mergeDirect(inout DirectReservoir r, uint data, uvec4 cell, vec3 pos, vec3 ng, vec3 normal, inout uint rng) {
	uint mass = (data >> 6) & 255u;
	if (mass == 0u) return;
	uint index = data & 63u;
	if (index >= cell.y) return;
	float target = directTarget(directCandidate(cell, index, pos), pos, ng, normal);
	float weight = unpackHalf2x16(data).y;
	streamDirect(r, index, target, target * weight * float(mass), mass, rng);
}

uvec2 directHistory(ivec2 pixel, uint signature, float depth) {
	if (any(lessThan(pixel, ivec2(0))) || any(greaterThanEqual(pixel, ivec2(pt.resolution.xy)))) return uvec2(0);
	uvec4 data = DirectHistory(pt.previousDiAddr).pixels[pixel.y * int(pt.resolution.x) + pixel.x];
	if (data.x != signature || abs(uintBitsToFloat(data.y) - depth) > 0.06 + depth * 0.012) return uvec2(0);
	return data.zw;
}

vec3 resampleDirect(uvec4 cell, uint count, PtSurface s, vec3 ng, vec3 pos, vec3 wo) {
	uint pixel = gl_GlobalInvocationID.y * pt.resolution.x + gl_GlobalInvocationID.x;
	uint rng = diffuseHash(pixel ^ diffuseHash(pt.frameIndex));
	uint signature = diffuseHash(cell.z ^ packSnorm4x8(vec4(ng, 0))) | 1u;
	vec3 relative = pos - pt.camPos.xyz;
	uvec2 temporal = uvec2(0);
	uvec2 spatial = uvec2(0);
	if (pt.previousCamera.w > 0.0) {
		vec3 prev = relative + pt.previousCamera.xyz;
		vec4 clip = pt.previousProjection * vec4(prev, 1);
		if (clip.w > 0.001) {
			vec2 uv = clip.xy / clip.w * 0.5 + 0.5;
			ivec2 center = ivec2(floor(uv * vec2(pt.resolution.xy) - pt.jitter.zw));
			float angle = randomLight(rng) * 2.0 * PT_PI;
			ivec2 offset = ivec2(round(vec2(cos(angle), sin(angle)) * (2.0 + 4.0 * randomLight(rng))));
			temporal = directHistory(center, signature, length(prev));
			spatial = directHistory(center + offset, signature, length(prev));
		}
	}

	uvec2 saved;
	uvec2 selected;
	vec2 weights;
	for (int k = 0; k < 2; ++k) {
		DirectReservoir r = DirectReservoir(0u, 0.0, 0.0, 0u);
		for (uint i = 0u; i < 8u; ++i) {
			uint index = min(count - 1u, uint((float(i) + randomLight(rng)) * (float(count) / 8.0)));
			float target = directTarget(directCandidate(cell, index, pos), pos, ng, s.normal);
			streamDirect(r, index, target, target * float(count), 1u, rng);
		}
		mergeDirect(r, temporal[k], cell, pos, ng, s.normal, rng);
		saved[k] = r.index | (min(r.mass, 4u) << 6) | packHalf2x16(vec2(0, min(directWeight(r), 65504.0)));
		mergeDirect(r, spatial[k], cell, pos, ng, s.normal, rng);
		selected[k] = r.index;
		weights[k] = directWeight(r);
	}
	vec3 first = evaluateBlockLight(directCandidate(cell, selected.x, pos), s, ng, pos, wo, false);
	vec3 second = selected.x == selected.y ? first : evaluateBlockLight(directCandidate(cell, selected.y, pos), s, ng, pos, wo, false);
	vec3 result = first * weights.x + second * weights.y;
	DirectHistory(pt.currentDiAddr).pixels[pixel] = uvec4(signature, floatBitsToUint(length(relative)), saved);
	return result * 0.5;
}
