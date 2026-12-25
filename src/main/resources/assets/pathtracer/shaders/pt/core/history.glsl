const uint DYNAMIC_DIFFUSE_GUIDE = 1u << 31;

uint diffuseMaterialGuide(SurfacePixel surface) {
	return (surface.guides.z & ~DYNAMIC_DIFFUSE_GUIDE)
		| (surface.diffuse.a == 0.0 ? DYNAMIC_DIFFUSE_GUIDE : 0u);
}

vec4 diffuseHistory(SurfacePixel surface, vec3 cameraRelative, ivec2 halfSize, ivec2 currentHalfPixel,
		out bool samePixel) {
	samePixel = false;
	bool dynamicSurface = surface.diffuse.a == 0.0;
	if (pt.previousCamera.w == 0.0 || (dynamicSurface && !giDenoiseEnabled())) return vec4(0);
	vec3 previousRelative = cameraRelative + pt.previousCamera.xyz;
	vec4 clip = pt.previousProjection * vec4(previousRelative, 1);
	if (clip.w <= 0.0) return vec4(0);
	vec2 uv = clip.xy / clip.w * 0.5 + 0.5;
	if (any(lessThan(uv, vec2(0))) || any(greaterThanEqual(uv, vec2(1)))) return vec4(0);
	ivec2 pixel = ivec2(uv * vec2(pt.resolution.xy) - pt.jitter.zw);
	ivec2 hp = min(pixel / 2, halfSize - 1);
	DiffusePixel previous = DiffusePixels(pt.previousGiAddr).pixels[pixelIndex(hp, halfSize.x)];
	vec3 ng = unpackSnorm4x8(surface.guides.x).xyz;
	vec3 ns = unpackSnorm4x8(surface.guides.y).xyz;
	ivec2 previousPixel = diffuseSamplePixel(hp, pt.frameIndex - 1u);
	vec3 previousPosition = cameraDirectionAt(previousPixel, pt.previousInverseProjection, pt.jitter.zw) * uintBitsToFloat(previous.guides.x);
	float tolerance = min(0.16, 0.018 + length(previousRelative) * 0.001);
	uint material = diffuseMaterialGuide(surface);
	vec3 error = previousPosition - previousRelative;
	if (previous.radianceCount.a == 0.0 || ((previous.guides.w ^ material) & DYNAMIC_DIFFUSE_GUIDE) != 0u
			|| (dynamicSurface && (previous.guides.w != material || length(error) > min(0.09, 0.03 + length(previousRelative) * 0.002)))
			|| dot(ng, unpackSnorm4x8(previous.guides.y).xyz) < (dynamicSurface ? 0.985 : 0.94)
			|| dot(ns, unpackSnorm4x8(previous.guides.z).xyz) < 0.8
			|| abs(dot(ng, error)) > tolerance)
		return vec4(0);

	samePixel = all(equal(hp, currentHalfPixel));
	return previous.radianceCount;
}
