struct PathRecord {
	vec3 segment;
	uint endpoint;
	uvec4 data;
};

layout(buffer_reference, scalar) buffer PathHistory { PathRecord paths[]; };

struct PathReservoir {
	vec3 segment;
	uint endpoint;
	vec3 color;
	float sum;
	uint mass;
	uint age;
};

void addPath(inout PathReservoir r, vec3 segment, uint endpoint, vec3 color, uint mass, uint age, inout uint rng) {
	float weight = pt_luminance(color) * float(mass);
	r.mass += mass;
	r.sum += weight;
	if (weight > 0.0 && randomLight(rng) * r.sum < weight) {
		r.segment = segment;
		r.endpoint = endpoint;
		r.color = color;
		r.age = age;
	}
}

bool validPath(vec3 origin, vec3 segment, uint endpoint) {
	Hit h;
	float d = length(segment);
	if (d <= 0.0) return false;
	vec3 direction = segment / d;
	if (endpoint == 0u) return !traceSegment(origin, direction, false, 8192.0, gl_RayFlagsTerminateOnFirstHitEXT, h);
	float tolerance = 0.002 + 0.00005 * d;
	if (!traceSegment(origin, direction, false, min(d + tolerance, 8192.0), gl_RayFlagsNoneEXT, h)) return false;
	if (abs(h.t - d) > tolerance) return false;
	return section(h.entry).packedUV != 0u && (hitInfo(h).y & (MATERIAL_GLASS | MATERIAL_WATER)) == 0u;
}

void reusePath(inout PathReservoir r, inout vec3 total, ivec2 coord, ivec2 size, bool halfRes, vec3 receiver, vec3 ng,
		vec3 ns, uint signature, inout uint rng) {
	if (any(lessThan(coord, ivec2(0))) || any(greaterThanEqual(coord, size))) return;
	PathRecord old = PathHistory(pt.previousPathAddr).paths[pixelIndex(coord, size.x)];
	if (old.data.x != signature) return;
	uint mass = (old.data.w >> 16) & 255u;
	uint age = old.data.w >> 24;
	if (mass == 0u || age >= 5u) return;
	ivec2 pixel = halfRes ? diffuseSamplePixel(coord, pt.frameIndex - 1u) : coord;
	vec3 offset = cameraDirectionAt(pixel, pt.previousInverseProjection, pt.jitter.zw) * uintBitsToFloat(old.data.y) - receiver;
	float tolerance = min(0.15, 0.012 + length(receiver) * 0.0015);
	if (abs(dot(ng, offset)) > tolerance || length(offset) > 0.5) return;
	vec3 color = vec3(unpackHalf2x16(old.data.z), unpackHalf2x16(old.data.w).x);
	vec3 segment = old.segment;
	float confidence = 1.0;
	if (old.endpoint != 0u) {
		segment += offset;
		float d0 = length(old.segment);
		float d1 = length(segment);
		if (min(d0, d1) < 0.04) return;
		if (!halfRes || tracePass == PASS_RR_GATHER) {
			confidence = 1.0 - smoothstep(0.0025, 0.0625, dot(offset, offset) / (d0 * d0));
			if (confidence == 0.0) return;
		}
		vec3 w0 = old.segment / d0;
		vec3 w1 = segment / d1;
		vec3 n = unpackSnorm4x8(old.endpoint).xyz;
		float c0 = -dot(n, w0);
		float c1 = -dot(n, w1);
		if (min(c0, c1) < 0.01 || dot(ng, w1) <= 0.0) return;
		float jacobian = (c1 * d0 * d0) / (c0 * d1 * d1);
		float ratio = jacobian * dot(ns, w1) / max(dot(ns, w0), 0.001);
		if (ratio < 0.25 || ratio > 4.0) return;
		if (!halfRes || tracePass == PASS_RR_GATHER) confidence *= min(ratio, 1.0 / ratio);
		color *= ratio;
	}
	if (!validPath(pt.camPos.xyz + (receiver - pt.previousCamera.xyz) + ng * 0.002, segment, old.endpoint)) return;
	if (!halfRes || tracePass == PASS_RR_GATHER) {
		total = mix(total, color, 0.25 * confidence);
		return;
	}
	total += color * float(mass);
	addPath(r, segment, old.endpoint, color, mass, age + 1u, rng);
}

vec3 pathEstimate(PathReservoir r) {
	float mean = r.sum / float(r.mass);
	return r.color * (mean / max(pt_luminance(r.color), 1e-10));
}

vec3 resolvePaths(PathReservoir r, vec3 fresh, SurfacePixel surface, vec3 relative, ivec2 coord, ivec2 size, bool halfRes, uint rng) {
	int index = pixelIndex(coord, size.x);
	PathHistory outputPaths = PathHistory(pt.currentPathAddr);
	outputPaths.paths[index] = PathRecord(vec3(0), 0u, uvec4(0));
	if (r.mass == 0u) return vec3(0);
	vec3 ng = unpackSnorm4x8(surface.guides.x).xyz;
	vec3 ns = normalize(unpackSnorm4x8(surface.guides.y).xyz);
	uint signature = diffuseHash(surface.guides.x ^ diffuseHash(surface.guides.y) ^ skySignature()) | 1u;
	vec3 total = fresh * float(r.mass);
	PathReservoir temporal = r;
	vec3 prev = relative + pt.previousCamera.xyz;
	vec4 clip = pt.previousProjection * vec4(prev, 1);
	if (pt.previousCamera.w > 0.0 && clip.w > 0.001) {
		vec2 uv = clip.xy / clip.w * 0.5 + 0.5;
		if (all(greaterThanEqual(uv, vec2(0))) && all(lessThan(uv, vec2(1)))) {
			ivec2 center = ivec2(uv * vec2(pt.resolution.xy) - pt.jitter.zw) / (halfRes ? 2 : 1);
			float angle = randomLight(rng) * 2.0 * PT_PI;
			float radius = halfRes ? 1.5 + randomLight(rng) * 3.0 : 7.0 + randomLight(rng) * 17.0;
			ivec2 delta = ivec2(round(vec2(cos(angle), sin(angle)) * radius));
			if (halfRes && tracePass != PASS_RR_GATHER) {
				reusePath(r, total, center, size, halfRes, prev, ng, ns, signature, rng);
				temporal = r;
			}
			reusePath(r, total, center + delta, size, halfRes, prev, ng, ns, signature, rng);
		}
	}
	vec3 history = halfRes && tracePass != PASS_RR_GATHER ? pathEstimate(temporal) : fresh;
	if (temporal.endpoint != 0xffffffffu && maxc(history) < 65504.0) {
		uint meta = (min(temporal.mass, halfRes && tracePass != PASS_RR_GATHER ? 2u : 1u) << 16) | (temporal.age << 24);
		uvec4 data = uvec4(signature, floatBitsToUint(surface.directDepth.a), packHalf2x16(history.rg),
			packHalf2x16(vec2(history.b, 0.0)) | meta);
		outputPaths.paths[index] = PathRecord(temporal.segment, temporal.endpoint, data);
	}
	return total / float(r.mass);
}
