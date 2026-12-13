#ifndef PT_LABPBR_GLSL
#define PT_LABPBR_GLSL

vec3 pt_labpbr_normal(vec4 n, mat3 tbn) {
	vec2 xy = n.rg * 2.0 - 1.0;
#ifdef PT_LABPBR_NORMAL_OPENGL
	xy.y = -xy.y;
#endif
	float z = sqrt(max(1.0 - dot(xy, xy), 0.0));
	return normalize(tbn * vec3(xy, z));
}

float pt_labpbr_ao(vec4 n) { return n.b; }
float pt_labpbr_height(vec4 n) { return n.a; }

float pt_labpbr_roughness(vec4 s) {
	float r = 1.0 - s.r;
	return max(r * r, 0.002);
}

const vec3 PT_METAL_N[8] = vec3[8](
	vec3(2.9114, 2.9497, 2.5845),
	vec3(0.18299, 0.42108, 1.3734),
	vec3(1.3456, 0.96521, 0.61722),
	vec3(3.1071, 3.1812, 2.3230),
	vec3(0.27105, 0.67693, 1.3164),
	vec3(1.9100, 1.8300, 1.4400),
	vec3(2.3757, 2.0847, 1.8453),
	vec3(0.15943, 0.14512, 0.13547)
);
const vec3 PT_METAL_K[8] = vec3[8](
	vec3(3.0893, 2.9318, 2.7670),
	vec3(3.4242, 2.3459, 1.7704),
	vec3(7.4746, 6.3995, 5.3031),
	vec3(3.3314, 3.3291, 3.1350),
	vec3(3.6092, 2.6248, 2.2921),
	vec3(3.5100, 3.4000, 3.1800),
	vec3(4.2655, 3.7153, 3.1365),
	vec3(3.9291, 3.1900, 2.3808)
);

vec3 pt_f0_from_ior(vec3 n, vec3 k) {
	return ((n - 1.0) * (n - 1.0) + k * k) / ((n + 1.0) * (n + 1.0) + k * k);
}

vec3 pt_labpbr_f0(vec4 s, vec3 albedo, out float metallic) {
	int g = int(s.g * 255.0 + 0.5);
	if (g < 230) {
		metallic = 0.0;
		return vec3(float(g) / 255.0);
	}
	metallic = 1.0;
	if (g <= 237) return pt_f0_from_ior(PT_METAL_N[g - 230], PT_METAL_K[g - 230]);
	return albedo;
}

float pt_labpbr_porosity(vec4 s) {
	int b = int(s.b * 255.0 + 0.5);
	return b <= 64 ? float(b) / 64.0 : 0.0;
}
float pt_labpbr_sss(vec4 s) {
	int b = int(s.b * 255.0 + 0.5);
	return b > 64 ? float(b - 65) / 190.0 : 0.0;
}

float pt_labpbr_emission(vec4 s) {
	int a = int(s.a * 255.0 + 0.5);
	return a == 255 ? 0.0 : float(a) / 254.0;
}

#endif
