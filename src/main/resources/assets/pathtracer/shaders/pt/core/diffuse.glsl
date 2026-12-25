void gatherDiffuse(ivec2 hp, ivec2 halfSize) {
	ivec2 pixel = diffuseSamplePixel(hp, pt.frameIndex);
	SurfacePixel surface = SurfacePixels(pt.surfacesAddr).pixels[pixelIndex(pixel, int(pt.resolution.x))];
	DiffusePixel result = DiffusePixel(vec4(0), uvec4(0));
	uint index = uint(pixelIndex(hp, halfSize.x));
	uint stride = cacheStride(halfSize);
	if (pt.currentPathAddr != uint64_t(0) && (surface.directDepth.a <= 0.0 || surface.diffuse.a == 0.0)) {
		PathHistory(pt.currentPathAddr).paths[index] = PathRecord(vec3(0), 0u, uvec4(0));
	}
	bool trainCache = worldCacheEnabled() && index % stride == pt.frameIndex % stride;
	CacheEntry update = CacheEntry(ivec4(0), uvec4(0), vec4(0), 0u, 0u, 0u, 0u);
	float depth = surface.directDepth.a;
	if (depth > 0.0) {
		vec3 ng = unpackSnorm4x8(surface.guides.x).xyz;
		vec3 ns = normalize(unpackSnorm4x8(surface.guides.y).xyz);
		vec3 relative = cameraDirection(pixel) * depth;
		vec3 value = vec3(0);
		uint budget = clamp(pt.renderOptions.z, 1u, 4u);
		bool shadowed = pt_luminance(surface.directDepth.rgb) < 0.16;
		uint samples = shadowed || (giDenoiseEnabled() && surface.diffuse.a == 0.0) ? budget : max(1u, budget / 2u);
		if (maxc(surface.diffuse.rgb) <= 0.002) samples = 1u;
		bool samePixel;
		vec4 history = diffuseHistory(surface, relative, halfSize, hp, samePixel);
		if (samples > 2u && giDenoiseEnabled() && history.a >= 16.0 && samePixel
				&& dot(pt.previousCamera.xyz, pt.previousCamera.xyz) < 0.0004 && pt.frameIndex % 5u != 0u) {
			samples = 2u;
		}

		bool reuse = pt.currentPathAddr != uint64_t(0) && surface.diffuse.a > 0.0;
		uint pathSeed = diffuseHash(index ^ diffuseHash(pt.frameIndex + 197u));
		PathReservoir paths = PathReservoir(vec3(0), 0u, vec3(0), 0.0, 0u, 0u);
		for (uint j = 0u; j < samples; j++) {
			vec3 wi = diffuseDirection(ns, uvec2(hp), j, samples);
			if (dot(ng, wi) <= 0.0) continue;
			float hitDistance;
			CacheEntry candidate;
			uint endpoint;
			vec3 sampleValue = secondaryRadiance(pt.camPos.xyz + relative + ng * 0.002, wi,
				diffuseHash((index + 271u * j) ^ diffuseHash(pt.frameIndex)), trainCache && j == 0u, true, true, candidate, hitDistance, endpoint);
			if (reuse) addPath(paths, wi * abs(hitDistance), endpoint, sampleValue, 1u, 0u, pathSeed);
			value += sampleValue;
			if (j == 0u) update = candidate;
		}
		value /= float(samples);
		if (reuse) {
			paths.mass = samples;
			value = resolvePaths(paths, value, surface, relative, hp, halfSize, true, pathSeed);
		}
		float count = min(history.a + 1.0, surface.diffuse.a == 0.0 ? 5.0 : (giDenoiseEnabled() ? 24.0 : 12.0));
		result.radianceCount = vec4(mix(history.rgb, value, 1.0 / count), count);
		result.guides = uvec4(floatBitsToUint(depth), surface.guides.xy, diffuseMaterialGuide(surface));
	}
	DiffusePixels(pt.currentGiAddr).pixels[index] = result;
	if (trainCache) CacheEntries(pt.cacheUpdatesAddr).entries[index / stride] = update;
}

struct SpatialMoments {
	vec3 sum;
	float weight;
	vec2 luma;
	float peakLuma;
	float peakWeight;
	vec3 peak;
	uint count;
};

void addSpatialSample(inout SpatialMoments stats, vec3 sampleValue, float weight) {
	if (weight <= 0.0) return;
	float y = max(pt_luminance(sampleValue), 0.0);
	stats.sum += weight * sampleValue;
	stats.weight += weight;
	stats.luma += weight * vec2(y, y * y);
	stats.count++;
	if (y > stats.peakLuma) {
		stats.peakLuma = y;
		stats.peakWeight = weight;
		stats.peak = sampleValue;
	}
}

vec3 resolveSpatialSamples(SpatialMoments stats, float deviationLimit) {
	if (stats.weight <= 0.0) return vec3(0);
	float neighbors = stats.weight - stats.peakWeight;
	if (giDenoiseEnabled() && stats.count >= 4u && neighbors >= 0.5 * stats.weight) {
		float peak = stats.peakLuma;
		vec2 moments = (stats.luma - stats.peakWeight * vec2(peak, peak * peak)) / neighbors;
		float deviation = sqrt(max(moments.y - moments.x * moments.x, 0.0));
		float limit = max(3.0 * moments.x + 0.003, moments.x + deviationLimit * deviation);
		if (peak > limit) stats.sum -= stats.peakWeight * stats.peak * (1.0 - limit / peak);
	}
	return max(stats.sum / stats.weight, vec3(0));
}

vec3 resolveDiffuse(SurfacePixel surface, ivec2 pixel, ivec2 halfSize) {
	float depth = surface.directDepth.a;
	if (depth <= 0.0 || maxc(surface.diffuse.rgb) <= 0.0) return vec3(0);
	vec3 ng = unpackSnorm4x8(surface.guides.x).xyz;
	vec3 ns = unpackSnorm4x8(surface.guides.y).xyz;
	vec3 position = cameraDirection(pixel) * depth;
	SpatialMoments stats = SpatialMoments(vec3(0), 0.0, vec2(0), 0.0, 0.0, vec3(0), 0u);
	for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
		ivec2 hp = pixel / 2 + ivec2(x, y);
		if (any(lessThan(hp, ivec2(0))) || any(greaterThanEqual(hp, halfSize))) continue;
		DiffusePixel samplePixel = DiffusePixels(pt.currentGiAddr).pixels[pixelIndex(hp, halfSize.x)];
		if (samplePixel.radianceCount.a == 0.0) continue;
		if (((samplePixel.guides.w ^ diffuseMaterialGuide(surface)) & DYNAMIC_DIFFUSE_GUIDE) != 0u) continue;
		vec3 sampleNg = unpackSnorm4x8(samplePixel.guides.y).xyz;
		vec3 sampleNs = unpackSnorm4x8(samplePixel.guides.z).xyz;
		if (dot(ng, sampleNg) < 0.8 || dot(ns, sampleNs) < 0.7) continue;
		ivec2 sampleCoord = diffuseSamplePixel(hp, pt.frameIndex);
		vec3 delta = cameraDirection(sampleCoord) * uintBitsToFloat(samplePixel.guides.x) - position;
		float planeError = abs(dot(ng, delta));
		float tolerance = min(0.25, 0.025 + depth * 0.0015);
		if (planeError >= tolerance) continue;
		vec2 pixelDelta = vec2(pixel - sampleCoord);
		float w = (1.0 - planeError / tolerance) / (1.0 + dot(pixelDelta, pixelDelta));
		vec3 sampleValue = tracePass != PASS_RR_UPSAMPLE && giDenoiseEnabled()
			? FilteredGi(pt.filteredDiffuseAddr).pixels[pixelIndex(hp, halfSize.x)].rgb : samplePixel.radianceCount.rgb;
		addSpatialSample(stats, sampleValue, w);
	}
	return stats.weight > 0.0 ? surface.diffuse.rgb * stats.sum / stats.weight : vec3(0);
}
