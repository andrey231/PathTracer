float D_GGX(float NdotH, float a) {
	float a2 = a * a;
	float d = NdotH * NdotH * (a2 - 1.0) + 1.0;
	return a2 / (PT_PI * d * d);
}

float V_SmithGGXCorrelated(float NdotV, float NdotL, float a) {
	float a2 = a * a;
	float gv = NdotL * sqrt(NdotV * NdotV * (1.0 - a2) + a2);
	float gl = NdotV * sqrt(NdotL * NdotL * (1.0 - a2) + a2);
	return 0.5 / max(gv + gl, 1e-6);
}

vec3 F_Schlick(vec3 f0, float VdotH) {
	return f0 + (1.0 - f0) * pow(1.0 - VdotH, 5.0);
}

vec3 pt_brdf(PtSurface s, vec3 ng, vec3 wi, vec3 wo) {
	vec3 n = s.normal;
	float NdotL = dot(n, wi);
	float NdotV = max(dot(n, wo), 1e-4);
	if (NdotL <= 0.0) return vec3(0.0);

	vec3 diffuse = s.albedo * (1.0 - s.metallic) / PT_PI;
#if SPECULAR
	vec3 h = normalize(wi + wo);
	float NdotH = max(dot(n, h), 0.0);
	float VdotH = max(dot(wo, h), 0.0);
	vec3 F = F_Schlick(s.f0, VdotH);
	vec3 spec = D_GGX(NdotH, s.roughness) * V_SmithGGXCorrelated(NdotV, NdotL, s.roughness) * F;
	return (diffuse * (1.0 - F) + spec) * NdotL * s.ao;
#else
	return diffuse * NdotL * s.ao;
#endif
}
