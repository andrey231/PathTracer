const uint CACHE_BANK_SIZE = 1u << 17;
const uint CACHE_UPDATES = 4096u;
const uint RR_CACHE_UPDATES = 32768u;
const uint CACHE_UPDATE_WIDTH = 512u;
const uint CACHE_MAX_AGE = 48u;
struct CacheEntry {
	ivec4 cellFace;
	uvec4 signature;
	vec4 radianceCount;
	uint stamp;
	uint bounceRG, bounceB;
	uint detail;
};
layout(buffer_reference, std430) buffer CacheEntries { CacheEntry entries[]; };

layout(buffer_reference, std430) buffer DeferredRays { uint count; uint pixels[]; };
layout(buffer_reference, std430, buffer_reference_align = 8) buffer HitPairs { uvec2 pairs[]; };
uint deferredSlot = 0u;
bool deferLighting = false;

bool rrCacheEnabled() { return (pt.resolution.w & FRAME_RR_CACHE) != 0u; }

bool worldCacheEnabled() { return (pt.resolution.w & FRAME_WORLD_CACHE) != 0u; }

uint cacheSlot(ivec4 key) {
	uint hash = diffuseHash(uint(key.x) ^ diffuseHash(uint(key.y)));
	return diffuseHash(hash ^ diffuseHash(uint(key.z)) ^ uint(key.w)) & (CACHE_BANK_SIZE - 1u);
}

uint skySignature() {
	uint weather = uint(clamp(pt.skyColor.w, 0.0, 1.0) * 8.0);
	uint sun = packSnorm4x8(vec4(pt.sunDir.xyz, 0));
	uint moon = packSnorm4x8(vec4(pt.moonDir.xyz, pt.moonDir.w));
	return diffuseHash(uint(pt.cacheAnchorEpoch.w) ^ diffuseHash(sun) ^ diffuseHash(moon) ^ weather ^ (uint(pt.camPos.w * 8.0) << 8));
}

uint cacheStride(ivec2 halfSize) {
	uint total = uint(halfSize.x) * uint(halfSize.y);
	return max(1u, (total + CACHE_UPDATES - 1u) / CACHE_UPDATES);
}

uint cacheUpdateCount(ivec2 halfSize, uint stride) {
	uint total = uint(halfSize.x) * uint(halfSize.y);
	uint phase = pt.frameIndex % stride;
	return total <= phase ? 0u : (total - phase - 1u) / stride + 1u;
}

vec3 cachedBounce(CacheEntry entry) {
	return vec3(unpackHalf2x16(entry.bounceRG), unpackHalf2x16(entry.bounceB).x);
}

void storeBounce(inout CacheEntry entry, vec3 bounce) {
	bounce = clamp(bounce, 0.0, 65504.0);
	entry.bounceRG = packHalf2x16(bounce.rg);
	entry.bounceB = packHalf2x16(vec2(bounce.b, 0));
}

bool cacheMatches(CacheEntry entry, CacheEntry key) {
	return entry.stamp != 0u && pt.frameIndex + 1u - entry.stamp <= CACHE_MAX_AGE
		&& entry.cellFace == key.cellFace && entry.signature == key.signature;
}

uint refinement(CacheEntry entry) {
	float n = entry.radianceCount.a;
	vec3 mean = entry.radianceCount.rgb;
	float contrast = uintBitsToFloat(entry.detail) / (dot(mean, mean) + 0.0001);
	if (n < 12.0 || contrast < 0.04) return 0u;
	if (n >= 160.0 && contrast > 0.8) return 3u;
	if (n >= 48.0 && contrast > 0.25) return 2u;
	return 1u;
}

ivec4 refinedFace(ivec4 face, uint address) {
	uint level = address >> 9u;
	ivec3 offset = ivec3(uvec3(address, address >> 3u, address >> 6u) & 7u);
	return ivec4(face.xyz * (1 << level) + offset, int(uint(face.w) | (level << 30u)));
}

void mergeLighting(CacheEntry update, uint slot) {
	CacheEntries cache = CacheEntries(pt.worldCacheAddr);
	float variance = 0.0;
	uint stamp = pt.frameIndex + 1u;

	uint oldStamp = atomicExchange(cache.entries[slot].stamp, stamp);
	if (oldStamp == stamp) return;
	vec4 result = update.radianceCount;
	vec3 bounce = cachedBounce(update);
	if (oldStamp != 0u && stamp - oldStamp <= CACHE_MAX_AGE
			&& cache.entries[slot].cellFace == update.cellFace && cache.entries[slot].signature == update.signature) {
		vec4 old = cache.entries[slot].radianceCount;
		float count = min(old.a + 1.0, rrCacheEnabled() ? 256.0 : 8.0);
		float weight = 1.0 / min(count, rrCacheEnabled() ? 96.0 : 32.0);
		if (rrCacheEnabled() && slot < CACHE_BANK_SIZE) {
			vec3 delta = result.rgb - old.rgb;
			float previous = uintBitsToFloat(cache.entries[slot].detail);
			variance = (1.0 - weight) * (previous + weight * dot(delta, delta));
		}
		result = vec4(mix(old.rgb, result.rgb, weight), count);
		vec3 oldBounce = vec3(unpackHalf2x16(cache.entries[slot].bounceRG), unpackHalf2x16(cache.entries[slot].bounceB).x);
		bounce = mix(oldBounce, bounce, weight);
	}
	cache.entries[slot].detail = floatBitsToUint(variance);
	cache.entries[slot].cellFace = update.cellFace;
	cache.entries[slot].signature = update.signature;
	cache.entries[slot].radianceCount = result;
	storeBounce(update, bounce);
	cache.entries[slot].bounceRG = update.bounceRG;
	cache.entries[slot].bounceB = update.bounceB;
}

void updateWorldCache(uint index, ivec2 halfSize) {
	if (index >= (rrCacheEnabled() ? RR_CACHE_UPDATES : cacheUpdateCount(halfSize, cacheStride(halfSize)))) return;
	CacheEntry update = CacheEntries(pt.cacheUpdatesAddr).entries[index];
	if (update.radianceCount.a == 0.0) return;
	mergeLighting(update, cacheSlot(update.cellFace));
	if (rrCacheEnabled() && update.detail != 0u) {
		update.cellFace = refinedFace(update.cellFace, update.detail);
		mergeLighting(update, CACHE_BANK_SIZE + cacheSlot(update.cellFace));
	}
}
