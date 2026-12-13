float sunHeightFade(vec3 d) { return smoothstep(-0.02, 0.12, d.y); }

vec3 pt_sun_irradiance() {
	vec3 d = normalize(pt.sunDir.xyz);
	vec3 warm = mix(vec3(1.0, 0.55, 0.3), vec3(1.0, 0.97, 0.92), smoothstep(0.0, 0.35, d.y));
	return warm * SUN_INTENSITY * sunHeightFade(d) * mix(mix(0.15, 0.045, pt.camPos.w), 1.0, pt.skyColor.w);
}

vec3 pt_moon_irradiance() {
	vec3 d = normalize(pt.moonDir.xyz);
	return vec3(0.7, 0.8, 1.0) * MOON_INTENSITY * pt.moonDir.w * sunHeightFade(d) * mix(0.2, 1.0, pt.skyColor.w);
}

vec3 pt_sky(vec3 dir) {
	if (pt.sunDir.w <= 0.0) {

		return pt_srgb_to_linear(pt.skyColor.rgb) * 0.05;
	}
	vec3 zenith = pt_srgb_to_linear(pt.skyColor.rgb);
	vec3 horizon = mix(zenith, vec3(dot(zenith, vec3(0.333))) * 1.3 + 0.05 * pt_luminance(zenith), 0.6);
	float up = clamp(dir.y, 0.0, 1.0);
	vec3 sky = mix(horizon, zenith, pow(up, 0.5));
	if (dir.y < 0.0) sky *= 0.3;

	vec3 sd = normalize(pt.sunDir.xyz);
	float towardsSun = pow(max(dot(dir, sd), 0.0), 4.0);
	sky += pt_srgb_to_linear(pt.sunsetColor.rgb) * pt.sunsetColor.a * towardsSun;

	sky *= mix(mix(0.82, 0.64, pt.camPos.w), 1.0, pt.skyColor.w);

	if (!pt_indirectSky) {
		vec4 sun = pt_sun_sprite(dir);
		sky += 1.6 * pt_srgb_to_linear(sun.rgb) * sun.a * pt.skyColor.w;
		vec4 moon = pt_moon_sprite(dir);
		sky += pt_srgb_to_linear(moon.rgb) * moon.a * pt.skyColor.w;
		sky += vec3(pt_stars(dir));
	}
	return sky;
}

vec3 pt_cloud(vec3 n, vec3 color) {
	vec3 base = pt_srgb_to_linear(color);
	float face = n.y > 0.5 ? 1.0 : (n.y < -0.5 ? 0.7 : (abs(n.x) > 0.5 ? 0.9 : 0.8));
	vec3 sd = normalize(pt.sunDir.xyz);
	float sun = max(dot(n, sd), 0.0) * smoothstep(-0.05, 0.15, sd.y) * pt.skyColor.w;
	return base * (face * CLOUD_BRIGHTNESS + 0.25 * sun);
}
