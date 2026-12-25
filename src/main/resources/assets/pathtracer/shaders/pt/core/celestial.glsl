vec4 pt_celestial_sprite(vec3 direction, vec3 axis, float width, vec4 rect) {
	if (pt.renderOptions.x == 0u) return vec4(0);
	float facing = dot(direction, axis);
	if (facing <= 0.0) return vec4(0);
	vec3 right = vec3(0, 0, 1);
	vec3 down = cross(right, axis);
	vec2 uv = vec2(dot(direction, right), dot(direction, down)) / (width * facing) + 0.5;
	if (any(lessThan(uv, vec2(0))) || any(greaterThan(uv, vec2(1)))) return vec4(0);
	return textureLod(pt_textures[nonuniformEXT((pt.renderOptions.x - 1u) * 3u)], mix(rect.xy, rect.zw, uv), 0.0);
}

vec4 pt_sun_sprite(vec3 direction) {
	return pt_celestial_sprite(direction, normalize(pt.sunDir.xyz), 0.6, pt.sunUv);
}

vec4 pt_moon_sprite(vec3 direction) {
	return pt_celestial_sprite(direction, normalize(pt.moonDir.xyz), 0.4, pt.moonUv);
}

layout(buffer_reference, std430) readonly buffer StarBins { uint words[]; };

vec3 starVector(StarBins bins, uint index) {
	return uintBitsToFloat(uvec3(bins.words[index], bins.words[index + 1u], bins.words[index + 2u]));
}

float pt_stars(vec3 direction) {
	if (pt.params.w <= 0.0 || pt.starsAddr == uint64_t(0)) return 0.0;
	float c = cos(pt.starAngle), s = sin(pt.starAngle);
	vec3 v = vec3(direction.z, direction.y, -direction.x);
	vec3 d = vec3(v.x, c * v.y + s * v.z, -s * v.y + c * v.z);
	float longitude = abs(d.x) + abs(d.z) > 0.0 ? atan(d.z, d.x) : 0.0;
	uint column = uint((longitude / 6.283185307 + 0.5) * 128.0) % 128u;
	uint row = min(uint((asin(clamp(d.y, -1.0, 1.0)) / 3.141592654 + 0.5) * 64.0), 63u);
	StarBins bins = StarBins(pt.starsAddr);
	uint header = (row * 128u + column) * 2u;
	uint offset = bins.words[header], count = bins.words[header + 1u];
	for (uint i = 0u; i < count; ++i, offset += 9u) {
		vec3 origin = starVector(bins, offset);
		vec3 u = starVector(bins, offset + 3u), w = starVector(bins, offset + 6u);
		vec3 n = cross(u, w);
		float denom = dot(n, d);
		if (abs(denom) < 1e-6) continue;
		float t = dot(n, origin) / denom;
		if (t <= 0.0) continue;
		vec3 p = d * t - origin;
		vec2 uv = vec2(dot(p, u) / dot(u, u), dot(p, w) / dot(w, w));
		if (all(greaterThanEqual(uv, vec2(0))) && all(lessThanEqual(uv, vec2(1)))) return pt.params.w;
	}
	return 0.0;
}
