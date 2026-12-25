vec4 traceWeather(vec3 o, vec3 d, float limit) {
	rayQueryEXT rq;
	rayQueryInitializeEXT(rq, pt_scene, gl_RayFlagsNoOpaqueEXT, MASK_OVERLAY, o, 0.0, d, limit);
	float transmission = 1.0, weights = 0.0;
	vec3 weighted = vec3(0);
	while (rayQueryProceedEXT(rq)) {
		SectionEntry e = section(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false));
		int geom = rayQueryGetIntersectionGeometryIndexEXT(rq, false);
		int prim = rayQueryGetIntersectionPrimitiveIndexEXT(rq, false);
		uint q = quadIndex(e, geom, prim);
		uvec2 info = infoBuffer(e).q[q];
		if ((info.y & (1u << 24)) == 0u) continue;
		vec2 uv = fract(hitUV(e, q, prim, rayQueryGetIntersectionBarycentricsEXT(rq, false)));
		vec4 texel = sampleAlbedo(texId(info), uv, 0.0);
		float alpha = texel.a * float(info.x >> 24) / 255.0;
		if (alpha < 0.01) continue;
		float sky = float((info.y >> 4) & 15u) / 15.0;
		float block = float(info.y & 15u) / 15.0;
		float day = smoothstep(-0.15, 0.34, pt.sunDir.y);
		vec3 light = vec3(0.65, 0.77, 1.0) * (0.10 + 0.72 * day) * sky + vec3(0.95, 0.72, 0.45) * block;
		float t = rayQueryGetIntersectionTEXT(rq, false);
		float w = alpha / (1.0 + 0.12 * t * t);
		vec3 drop = mix(texel.rgb, vec3(pt_luminance(texel.rgb)), 0.55);
		weighted += (0.045 + light) * pt_srgb_to_linear(drop) * w;
		weights += w;
		transmission *= 1.0 - alpha;
	}
	return vec4(weighted / max(weights, 0.0001), 1.0 - transmission);
}
