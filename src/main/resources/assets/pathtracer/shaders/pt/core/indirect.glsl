vec3 secondBounce(vec3 pos, vec3 ng, PtSurface surface, uint rng) {
	vec3 wi = diffuseDirection(surface.normal, uvec2(rng, diffuseHash(rng)), 0u, 1u);
	if (dot(ng, wi) <= 0.0) return vec3(0);
	vec3 origin = pos + ng * 0.002;
	Hit hit, glass;
	bool hasSurface = traceSceneGeometry(origin, wi, hit, glass);
	float limit = hasSurface ? hit.t : 8192.0;
	float tCloud;
	vec3 cloudNormal, cloudColor;
	vec3 light;
	if (traceClouds(origin, wi, limit, tCloud, cloudNormal, cloudColor)) {
		bool previous = pt_indirectSky;
		pt_indirectSky = true;
		light = pt_cloud(cloudNormal, cloudColor * pt.cloudB.rgb) * ptSkyLightScale;
		pt_indirectSky = previous;
		limit = tCloud;
	} else if (hasSurface) {
		vec3 lastNormal;
		uint material;
		bool dynamicSurface;
		PtSurface last = readSurface(wi, hit, lastNormal, material, dynamicSurface);

		if (dynamicSurface) return vec3(0);
		light = directLight(last, lastNormal, origin + wi * hit.t, wi, maxc(last.emission) > 0.0,
			true, (pt.resolution.w & FRAME_SAMPLE_GI_LIGHTS) != 0u, diffuseHash(rng), false);
	} else {
		pt_indirectSky = true;
		light = pt_sky(wi) * (pt.sunDir.w > 0.0 ? ptSkyLightScale : 1.0);
	}
#ifdef PT_NETHER_LIT_SCATTER
	if (pt.params.z == 1.0 && hasSurface) light += pt_nether_scatter(limit, light);
#elif defined(PT_NETHER_SCATTER)
	if (pt.params.z == 1.0 && hasSurface) light += pt_nether_scatter(limit);
#endif
	if (glass.t > 0.0 && glass.t < limit) light *= glassAlongRay(origin, wi, limit);
	return light * surface.albedo * (1.0 - surface.metallic) * (1.0 - surface.f0) * surface.ao;
}

vec3 secondaryHitRadiance(vec3 origin, vec3 direction, Hit h, uint rng, bool trainCache, bool sampleLights, bool diffusePath, inout CacheEntry update, out uint endpoint) {
	vec3 ng;
	uint material;
	bool dynamicSurface;
	PtSurface surface = readSurface(direction, h, ng, material, dynamicSurface);
	vec3 pos = origin + direction * h.t;
	bool broadDiffuse = !dynamicSurface && surface.roughness >= 0.45 && surface.metallic <= 0.1
		&& maxc(surface.f0) <= 0.1 && maxc(surface.emission) <= 0.0;
	endpoint = broadDiffuse && (hitInfo(h).y & MATERIAL_WATER) == 0u ? packSnorm4x8(vec4(ng, 0)) : 0xffffffffu;
	bool voxel = rrCacheEnabled();
	bool canReuse = (tracePass != PASS_RR_CACHE_MISSES || !diffusePath) && broadDiffuse && worldCacheEnabled() && (!voxel || endpoint != 0xffffffffu);
	bool extraBounce = diffusePath && (rrProfile & 8u) == 0u && (pt.resolution.w & FRAME_SECOND_BOUNCE) != 0u;
	vec3 response = vec3(1);
	if (canReuse) {
		int scale = voxel ? 1 : 4;
		vec3 inside = pos - ng * 0.002;
		update.cellFace = ivec4(ivec3(floor(inside * float(scale))) + pt.cacheAnchorEpoch.xyz * scale,
			int(packSnorm4x8(vec4(ng, 0))));
		if (voxel) {
			uint plane = uint(int(round(dot(ng, fract(inside)) * 32.0)) & 63);
			update.cellFace.w |= int(plane << 24u);
		}
		uint key = voxel ? 0u : diffuseHash(material);
		uint mode = voxel ? (0x80000000u | (pt.resolution.w & (FRAME_SAMPLE_GI_LIGHTS | FRAME_SECOND_BOUNCE))) : 0u;
		update.signature = uvec4(section(h.entry).packedUV, key ^ packSnorm4x8(vec4(surface.normal, 0)),
			lightCell(pos).z, skySignature() ^ mode);
		if (voxel) response = surface.albedo * (1.0 - surface.metallic) * (1.0 - surface.f0) * surface.ao;
		if (!trainCache || voxel) {
			CacheEntries cache = CacheEntries(pt.worldCacheAddr);
			CacheEntry cached = cache.entries[cacheSlot(update.cellFace)];
			if (cacheMatches(cached, update) && cached.radianceCount.a >= (voxel ? 1.0 : 2.0)) {
				vec3 lighting = cached.radianceCount.rgb + (extraBounce ? cachedBounce(cached) : vec3(0));
				uint level = voxel ? refinement(cached) : 0u;
				if (level > 0u) {
					uvec3 sub = uvec3(fract(inside) * float(1u << level));
					update.detail = (level << 9u) | (sub.z << 6u) | (sub.y << 3u) | sub.x;
					if (!trainCache) {
						update.cellFace = refinedFace(update.cellFace, update.detail);
						CacheEntry fine = cache.entries[CACHE_BANK_SIZE + cacheSlot(update.cellFace)];
						if (cacheMatches(fine, update)) {
							vec3 local = fine.radianceCount.rgb + (extraBounce ? cachedBounce(fine) : vec3(0));
							lighting = mix(lighting, local, smoothstep(8.0, 48.0, fine.radianceCount.a));
						}
					}
				}
				if (!trainCache) {
					float confidence = smoothstep(8.0, 32.0, cached.radianceCount.a);
					uint cacheSeed = rng ^ 0x6a09e667u;
					if (!voxel || confidence >= 1.0 || randomLight(cacheSeed) < confidence) {
						return response * lighting + entityLighting(surface, ng, pos, direction, true);
					}
				}
			}
		}
	}
	if (tracePass == PASS_RR_CACHE_INPUT && diffusePath) {
		deferLighting = true;
		return vec3(0);
	}
	if (tracePass == PASS_TRAIN_RR_CACHE) {
		if (!canReuse) return vec3(0);
		surface.albedo = vec3(1);
		surface.metallic = 0.0;
		surface.f0 = vec3(0);
		surface.ao = 1.0;
	}
	vec3 result = directLight(surface, ng, pos, direction, !dynamicSurface && maxc(surface.emission) > 0.0,
		broadDiffuse, sampleLights && (pt.resolution.w & FRAME_SAMPLE_GI_LIGHTS) != 0u, rng, false);
	vec3 bounce = vec3(0);
	if (canReuse && trainCache) {
		update.radianceCount = vec4(result, 1);
		if (extraBounce) {
			bounce = secondBounce(pos, ng, surface, rng);
			storeBounce(update, bounce);
		}
	} else if (extraBounce && broadDiffuse && (!worldCacheEnabled() || voxel)) {
		bounce = secondBounce(pos, ng, surface, rng);
	}
	return result + bounce + entityLighting(surface, ng, pos, direction, broadDiffuse);
}

vec3 secondaryRadiance(vec3 origin, vec3 direction, uint rng, bool trainCache, bool sampleLights, bool diffusePath, out CacheEntry update, out float hitDistance, out uint endpoint) {
	endpoint = 0xffffffffu;
	update = CacheEntry(ivec4(0), uvec4(0), vec4(0), 0u, 0u, 0u, 0u);
	Hit h, glass;
	bool hit;
	bool stored = diffusePath && (pt.resolution.w & FRAME_SPECULAR_GI) != 0u;
	if (tracePass == PASS_RR_CACHE_MISSES && stored) {
		uvec2 ids = HitPairs(pt.previousGiAddr).pairs[deferredSlot];
		uvec2 triangle = HitPairs(pt.currentSpecularAddr).pairs[deferredSlot];
		vec2 bary = uintBitsToFloat(HitPairs(pt.previousSpecularAddr).pairs[deferredSlot]);
		float distance = uintBitsToFloat(triangle.y);
		h = Hit(int(ids.x), int(ids.y), int(triangle.x), bary, abs(distance));
		glass.t = distance < 0.0 ? 0.5 * h.t : -1.0;
		hit = true;
	} else {
		hit = traceSceneGeometry(origin, direction, h, glass);
	}
	float limit = hit ? h.t : 8192.0;
	float tCloud;
	vec3 nCloud, colorCloud;
	vec3 radiance;
	if (traceClouds(origin, direction, limit, tCloud, nCloud, colorCloud)) {
		bool previous = pt_indirectSky;
		pt_indirectSky = diffusePath;
		radiance = pt_cloud(nCloud, colorCloud * pt.cloudB.rgb) * (diffusePath ? ptSkyLightScale : 1.0);
		pt_indirectSky = previous;
		limit = tCloud;
		hitDistance = tCloud;
	} else if (hit) {
		hitDistance = section(h.entry).packedUV == 0u ? -h.t : h.t;
		radiance = secondaryHitRadiance(origin, direction, h, rng, trainCache, sampleLights, diffusePath, update, endpoint);
	} else {
		pt_indirectSky = true;
		endpoint = 0u;
		hitDistance = 8192.0;
		radiance = pt_sky(direction) * (diffusePath && pt.sunDir.w > 0.0 ? ptSkyLightScale : 1.0);
	}
	if (tracePass == PASS_RR_CACHE_INPUT && deferLighting && stored) {
		deferredSlot = atomicAdd(DeferredRays(pt.currentGiAddr).count, 1u);
		HitPairs(pt.previousGiAddr).pairs[deferredSlot] = uvec2(h.entry, h.geom);
		float distance = glass.t > 0.0 && glass.t < limit ? -h.t : h.t;
		HitPairs(pt.currentSpecularAddr).pairs[deferredSlot] = uvec2(h.prim, floatBitsToUint(distance));
		HitPairs(pt.previousSpecularAddr).pairs[deferredSlot] = floatBitsToUint(h.bary);
		return vec3(0);
	}
#ifdef PT_NETHER_LIT_SCATTER
	if (pt.params.z == 1.0 && diffusePath && hit) radiance += pt_nether_scatter(limit, radiance);
#elif defined(PT_NETHER_SCATTER)
	if (pt.params.z == 1.0 && diffusePath && hit) radiance += pt_nether_scatter(limit);
#endif
	if (glass.t > 0.0 && glass.t < limit) {
		endpoint = 0xffffffffu;
		return radiance * glassAlongRay(origin, direction, limit);
	}
	return radiance;
}
