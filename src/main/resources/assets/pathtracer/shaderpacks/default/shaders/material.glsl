#if LABPBR_NORMAL_OPENGL
#define PT_LABPBR_NORMAL_OPENGL
#endif

PtSurface pt_material(PtMaterialInput m) {
	PtSurface s;
	s.albedo = pt_srgb_to_linear(m.albedo.rgb * m.tint);
	s.alpha = m.albedo.a;

	vec3 ng = m.tbn[2];
#if NORMAL_MAPS
	s.normal = pt_labpbr_normal(m.normalTex, m.tbn);

	if (dot(s.normal, ng) < 0.05) s.normal = normalize(s.normal + ng * (0.05 - dot(s.normal, ng)));
#else
	s.normal = ng;
#endif

	s.roughness = pt_labpbr_roughness(m.specularTex);
	s.f0 = pt_labpbr_f0(m.specularTex, s.albedo, s.metallic);
	s.ao = pt_labpbr_ao(m.normalTex);
	s.porosity = pt_labpbr_porosity(m.specularTex);
	s.sss = pt_labpbr_sss(m.specularTex);

	float emission = pt_labpbr_emission(m.specularTex);

	if (emission == 0.0 && m.blockLight > 0 && m.specularTex.a > 0.999) emission = float(m.blockLight) / 15.0;
	s.emission = s.albedo * emission * EMISSION_INTENSITY;

	if ((m.flags & PT_FLAG_EMISSIVE) != 0) s.emission = s.albedo * FULLBRIGHT_INTENSITY;
	return s;
}
