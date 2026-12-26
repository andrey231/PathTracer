vec3 traceRrDiffuse(ivec2 pixel, SurfacePixel surface, vec3 direction, uint seed) {
	ivec2 coord = tracePass == PASS_RR_GATHER ? pixel / 2 : pixel;
	ivec2 size = ivec2(pt.resolution.xy);
	if (tracePass == PASS_RR_GATHER) size = (size + 1) / 2;
	float depth = surface.directDepth.a;
	vec3 normal = unpackSnorm4x8(surface.guides.y).xyz;
	vec3 geom = unpackSnorm4x8(surface.guides.x).xyz;
	bool diffuse = (rrProfile & 32u) == 0u && depth > 0.0 && (pt.resolution.w & FRAME_DIFFUSE_GI) != 0u && maxc(surface.diffuse.rgb) > 0.0;
	bool reuse = pt.currentPathAddr != uint64_t(0) && diffuse && surface.diffuse.a > 0.0;
	if (pt.currentPathAddr != uint64_t(0) && !reuse) {
		PathHistory(pt.currentPathAddr).paths[pixelIndex(coord, size.x)] = PathRecord(vec3(0), 0u, uvec4(0));
	}
	if (!diffuse) return vec3(0);
	PathReservoir paths = PathReservoir(vec3(0), 0u, vec3(0), 0.0, 0u, 0u);
	uint pathSeed = diffuseHash(seed + 197u);
	vec3 value = vec3(0);
	vec3 wi = diffuseDirection(normal, uvec2(pixel), 0u, 1u);
	if (dot(geom, wi) > 0.0) {
		CacheEntry ignored;
		float hitDistance;
		vec3 origin = pt.camPos.xyz + direction * depth + geom * 0.002;
		uint endpoint;
		value = secondaryRadiance(origin, wi, seed, false, ignored, hitDistance, endpoint);
		if (deferLighting) return vec3(0);
		if (reuse) {
			paths.segment = wi * abs(hitDistance);
			paths.endpoint = endpoint;
		}
	}
	if (reuse) {
		paths.mass = 1u;
		value = resolvePaths(paths, value, surface, direction * depth, coord, size, tracePass == PASS_RR_GATHER, pathSeed);
	}
	return value;
}

void gatherRrDiffuse(ivec2 hp, ivec2 size) {
	rrProfile = (pt.resolution.w >> 6) & 63u;
	ivec2 pixel = diffuseSamplePixel(hp, pt.frameIndex);
	int index = pixelIndex(pixel, int(pt.resolution.x));
	SurfacePixel surface = SurfacePixels(pt.surfacesAddr).pixels[index];
	uint seed = diffuseHash(uint(index) ^ diffuseHash(pt.frameIndex));
	vec3 value = traceRrDiffuse(pixel, surface, cameraDirection(pixel), seed);
	float valid = surface.directDepth.a > 0.0 && maxc(surface.diffuse.rgb) > 0.0 ? 1.0 : 0.0;
	if (valid > 0.0 && surface.diffuse.a > 0.0) {
		bool samePixel;
		vec4 previous = diffuseHistory(surface, cameraDirection(pixel) * surface.directDepth.a, size, hp, samePixel);
		valid = min(previous.a + 1.0, samePixel ? 16.0 : 3.0);
		value = mix(previous.rgb, value, 1.0 / valid);
	}
	uvec4 guides = uvec4(floatBitsToUint(surface.directDepth.a), surface.guides.xy, diffuseMaterialGuide(surface));
	DiffusePixels(pt.currentGiAddr).pixels[pixelIndex(hp, size.x)] = DiffusePixel(vec4(value, valid), guides);
}

void writeRayReconstruction(ivec2 pixel, SurfacePixel surface) {
	bool isolateMisses = (pt.resolution.w & FRAME_ISOLATE_MISSES) != 0u;
	rrProfile = isolateMisses && tracePass != PASS_RR_CACHE_MISSES ? 0u : (pt.resolution.w >> 6) & 63u;
	vec3 direction = cameraDirection(pixel);
	float depth = surface.directDepth.a;
	vec3 normal = unpackSnorm4x8(surface.guides.y).xyz;
	vec3 geom = unpackSnorm4x8(surface.guides.x).xyz;
	vec4 spec = unpackUnorm4x8(surface.reflection.w);
	vec3 radiance = surface.directDepth.rgb;
	uint seed = diffuseHash(uint(pixelIndex(pixel, int(pt.resolution.x))) ^ diffuseHash(pt.frameIndex));
	if (tracePass == PASS_RR_UPSAMPLE) {
		radiance += resolveDiffuse(surface, pixel, (ivec2(pt.resolution.xy) + 1) / 2);
	} else {
		radiance += surface.diffuse.rgb * traceRrDiffuse(pixel, surface, direction, seed);
		if (deferLighting) {
			DeferredRays queue = DeferredRays(pt.currentGiAddr);
			uint slot = deferredSlot;
			if ((pt.resolution.w & FRAME_SPECULAR_GI) == 0u) slot = atomicAdd(queue.count, 1u);
			queue.pixels[slot] = uint(pixelIndex(pixel, int(pt.resolution.x)));
			return;
		}
	}
	mirrorGuides.depth = 0.0;
	float specDistance = 0.0;
	if ((rrProfile & 16u) == 0u && (pt.resolution.w & FRAME_SPECULAR_GI) != 0u && reflective(surface.reflection, spec)) {
		float overlay = float(surface.reflection.y >> 24) / 255.0;
		if ((surface.reflection.z >> 24) != 0u) {
			vec3 reflectionNormal = unpackSnorm4x8(surface.reflection.z).xyz;
			radiance *= 1.0 - (1.0 - overlay) * reflectionFresnel(spec.rgb, dot(reflectionNormal, -direction));
		}
		radiance += (1.0 - overlay) * traceSpecular(surface.reflection, spec, direction, pixel, seed,
			spec.a <= MIRROR_ROUGHNESS, specDistance);
	}
	bool reflectedView = mirrorGuides.depth > 0.0;
	if (reflectedView) {
		depth = mirrorGuides.depth;
		normal = mirrorGuides.normal;
		surface.diffuse.rgb = mirrorGuides.diffuse;
		spec = mirrorGuides.specular;
		specDistance = 0.0;
	}
	float viewDepth = depth > 0.0 ? depth : 8192.0;
	vec4 centerRay = pt.invViewProj * vec4(0.0, 0.0, 0.5, 1.0);
	vec3 cameraForward = normalize(centerRay.xyz / centerRay.w);
	vec2 motion = vec2(0);
	bool validHistory = (pt.resolution.w & FRAME_HISTORY_VALID) != 0u;
	if (validHistory && !reflectedView && depth > 0.0 && surface.diffuse.a == 0.0) {
		motion = unpackHalf2x16(surface.guides.z);
	} else if (validHistory) {
		vec3 pos = direction * viewDepth + (depth > 0.0 ? pt.previousCamera.xyz : vec3(0));
		if (reflectedView) pos += mirrorGuides.motionOffset;
		vec4 previous = pt.previousProjection * vec4(pos, 1.0);
		if (previous.w > 0.0) {
			vec2 previousPixel = (previous.xy / previous.w * 0.5 + 0.5) * vec2(pt.resolution.xy);
			motion = clamp(previousPixel - (vec2(pixel) + 0.5 + pt.jitter.xy), vec2(-16384), vec2(16384));
		}
	}
	imageStore(rrColor, pixel, vec4(applyWaterVolume(radiance, surface.guides.w), 1.0));
	imageStore(rrDiffuse, pixel, vec4(surface.diffuse.rgb, 1.0));
	imageStore(rrSpecular, pixel, vec4(spec.rgb, 1.0));
	imageStore(rrNormals, pixel, vec4(depth > 0.0 ? normal : -direction, depth > 0.0 ? spec.a : 1.0));
	imageStore(rrDepth, pixel, vec4(max(0.001, viewDepth * dot(cameraForward, direction))));
	imageStore(rrMotion, pixel, vec4(motion, 0.0, 0.0));
	imageStore(rrSpecularDistance, pixel, vec4(abs(specDistance)));
}

void trainRrCache(uint index, ivec2 size) {
	if (index == 0u) DeferredRays(pt.currentGiAddr).count = 0u;
	uint total = uint(size.x) * uint(size.y);
	uint stride = (total + RR_CACHE_UPDATES - 1u) / RR_CACHE_UPDATES;
	uint seed = diffuseHash(index ^ diffuseHash(pt.frameIndex));
	uint source = index * stride + seed % stride;
	CacheEntry update = CacheEntry(ivec4(0), uvec4(0), vec4(0), 0u, 0u, 0u, 0u);
	if (source < total) {
		SurfacePixel s = SurfacePixels(pt.surfacesAddr).pixels[source];
		if (s.directDepth.a > 0.0 && maxc(s.diffuse.rgb) > 0.0) {
			ivec2 pixel = ivec2(int(source) % size.x, int(source) / size.x);
			vec3 ng = unpackSnorm4x8(s.guides.x).xyz;
			vec3 origin = pt.camPos.xyz + cameraDirection(pixel) * s.directDepth.a + ng * 0.002;
			vec3 wi = diffuseDirection(unpackSnorm4x8(s.guides.y).xyz, uvec2(pixel), 0u, 1u);
			if (dot(ng, wi) > 0.0) {
				float distance;
				uint endpoint;
				secondaryRadiance(origin, wi, seed, true, update, distance, endpoint);
			}
		}
	}
	CacheEntries(pt.cacheUpdatesAddr).entries[index] = update;
}
