void filterGi(ivec2 hp, ivec2 size, bool specular) {
	uint64_t source = specular ? pt.currentSpecularAddr : pt.currentGiAddr;
	uint64_t target = specular ? pt.filteredSpecularAddr : pt.filteredDiffuseAddr;
	int index = pixelIndex(hp, size.x);
	DiffusePixels history = DiffusePixels(source);
	DiffusePixel center = history.pixels[index];
	vec3 filtered = center.radianceCount.rgb;
	if (center.radianceCount.a > 0.0) {
		vec3 normal = normalize(unpackSnorm4x8(center.guides.y).xyz);
		float depth = uintBitsToFloat(center.guides.x);
		vec3 position = cameraDirection(diffuseSamplePixel(hp, pt.frameIndex)) * depth;
		float hitDistance = uintBitsToFloat(center.guides.w);
		float tolerance = min(0.18, 0.018 + depth * 0.001);
		SpatialMoments stats = SpatialMoments(vec3(0), 0.0, vec2(0), 0.0, 0.0, vec3(0), 0u);
		addSpatialSample(stats, filtered, 1.0);
		bool wide = !specular && (center.radianceCount.a <= 5.0 || depth > 24.0 || pt_luminance(filtered) < 0.1);
		int radius = wide ? 3 : 2;
		for (int y = -radius; y <= radius; y++) for (int x = -radius; x <= radius; x++) {
			if (x == 0 && y == 0) continue;
			ivec2 q = hp + ivec2(x, y);
			if (any(lessThan(q, ivec2(0))) || any(greaterThanEqual(q, size))) continue;
			DiffusePixel tap = history.pixels[pixelIndex(q, size.x)];
			if (tap.radianceCount.a <= 0.0) continue;
			float normalMatch = dot(normal, unpackSnorm4x8(tap.guides.y).xyz);
			if (normalMatch < (specular ? 0.94 : 0.85)) continue;
			if (specular && (tap.guides.z != center.guides.z
					|| !compatibleSpecularHit(hitDistance, uintBitsToFloat(tap.guides.w)))) continue;
			if (!specular && dot(unpackSnorm4x8(center.guides.z).xyz, unpackSnorm4x8(tap.guides.z).xyz) < 0.75) continue;
			if (!specular && ((center.guides.w ^ tap.guides.w) & DYNAMIC_DIFFUSE_GUIDE) != 0u) continue;
			vec3 delta = cameraDirection(diffuseSamplePixel(q, pt.frameIndex)) * uintBitsToFloat(tap.guides.x) - position;
			float planeError = abs(dot(normal, delta));
			if (planeError >= tolerance) continue;
			float radial = float(x * x + y * y);
			float weight = normalMatch * (1.0 - planeError / tolerance) / (1.0 + (wide ? 0.32 : 0.55) * radial);
			addSpatialSample(stats, tap.radianceCount.rgb, weight);
		}
		filtered = resolveSpatialSamples(stats, specular ? 4.0 : 2.5);
	}
	FilteredGi(target).pixels[index] = vec4(filtered, 0);
}
