vec3 diffuseDirection(vec3 n, uvec2 pixel, uint sampleIndex, uint samples) {
	uint seed = diffuseHash(pixel.x + 65537u * pixel.y + 0x9e3779b9u * pt.frameIndex);
	vec2 u = vec2(seed >> 16, seed & 65535u) * (1.0 / 65536.0);
	vec3 tangent = normalize(cross(abs(n.y) < 0.99 ? vec3(0, 1, 0) : vec3(1, 0, 0), n));
	float angle = 2.0 * PT_PI * (u.y + float(sampleIndex) / float(samples));
	u.x = fract(u.x + float(sampleIndex) * 0.618034);
	return sqrt(u.x) * (cos(angle) * tangent + sin(angle) * cross(n, tangent)) + sqrt(1.0 - u.x) * n;
}

ivec2 diffuseSamplePixel(ivec2 halfPixel, uint frame) {
	ivec2 phase = ivec2(int(frame & 1u), int((frame >> 1u) & 1u));
	return min(2 * halfPixel + phase, ivec2(pt.resolution.xy) - 1);
}
