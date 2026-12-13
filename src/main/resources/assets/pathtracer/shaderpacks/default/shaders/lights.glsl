#define PT_BLOCK_LIGHT_BOUNDED_RANGE

vec3 pt_block_light(vec3 color, float level, float d) {
	float range = level + 1.0;
	if (d >= range) return vec3(0.0);
	float x = d / range;
	float window = 1.0 - x * x * x * x;
	window *= window;
	return color * (BLOCK_LIGHT_INTENSITY * level / 15.0) * window / (d * d + 0.25);
}
