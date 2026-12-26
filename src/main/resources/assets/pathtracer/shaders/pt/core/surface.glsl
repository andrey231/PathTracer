vec2 grassOverlayUV(SectionEntry e, uvec2 info, ivec3 corners, vec2 bary) {
	PackedUVs overlays = PackedUVs(e.addr + uint64_t(e.quadCount) * 72ul);
	uint base = (texId(info) | ((info.x >> 24) << 12)) * 4u;
	return unpackUnorm2x16(overlays.uv[base + corners.x]) * (1.0 - bary.x - bary.y)
		+ unpackUnorm2x16(overlays.uv[base + corners.y]) * bary.x
		+ unpackUnorm2x16(overlays.uv[base + corners.z]) * bary.y;
}

PtSurface readSurface(vec3 dir, Hit h, out vec3 ng, out uint materialKey, out bool dynamicSurface) {
	SectionEntry e = section(h.entry);
	uint q = quadIndex(e, h.geom, h.prim);
	ivec3 c = triCorners(h.prim);
	Positions P = Positions(e.addr);
	vec3 p0 = P.p[q * 4 + c.x], p1 = P.p[q * 4 + c.y], p2 = P.p[q * 4 + c.z];
	vec2 t0 = readUV(e, q * 4 + c.x), t1 = readUV(e, q * 4 + c.y), t2 = readUV(e, q * 4 + c.z);
	vec2 uv = t0 * (1.0 - h.bary.x - h.bary.y) + t1 * h.bary.x + t2 * h.bary.y;
	uvec2 info = infoBuffer(e).q[q];
	bool grassOverlay = hasGrassOverlay(e, info);
	uint tex = grassOverlay ? 0u : texId(info);

	vec3 e1 = p1 - p0, e2 = p2 - p0;
	ng = normalize(cross(e1, e2));
	if (dot(ng, dir) > 0.0) ng = -ng;

	vec2 d1 = t1 - t0, d2 = t2 - t0;
	float det = d1.x * d2.y - d1.y * d2.x;
	vec3 T, B;
	if (abs(det) > 1e-12) {
		T = (e1 * d2.y - e2 * d1.y) / det;
		B = (e2 * d1.x - e1 * d2.x) / det;
		T = normalize(T - ng * dot(ng, T));
		B = normalize(B - ng * dot(ng, B) - T * dot(T, B));
	} else {
		T = normalize(abs(ng.y) < 0.99 ? cross(vec3(0, 1, 0), ng) : cross(vec3(1, 0, 0), ng));
		B = cross(ng, T);
	}

	PtMaterialInput m;
	float lod = tex == 0u ? terrainLod(e, q, h.prim, dir, primaryPixelAngle * h.t, e1, e2) : 0.0;
	if (tex != 0u && isCrystalBeam(info)) uv = fract(uv);
	if (lod > 0.0 && (pt.resolution.w & FRAME_UPSCALING) != 0u) {
		float scale = float(pt.resolution.y) / float(imageSize(pt_output).y);
		lod = max(0.0, lod + max(log2(scale), -0.6));
	}
	m.albedo = sampleAlbedo(tex, uv, lod);
	if (tex == 0u) {
		m.normalTex = textureLod(pt_atlas_normal, uv, 0.0);
		m.specularTex = textureLod(pt_atlas_specular, uv, 0.0);
	} else {
		uint base = (tex - 1u) * 3u;
		m.normalTex = textureLod(pt_textures[nonuniformEXT(base + 1u)], uv, 0.0);
		m.specularTex = textureLod(pt_textures[nonuniformEXT(base + 2u)], uv, 0.0);
	}
	m.tint = vec3((info.x >> 16) & 255u, (info.x >> 8) & 255u, info.x & 255u) / 255.0;
	if (grassOverlay) {
		vec2 overlayUV = grassOverlayUV(e, info, c, h.bary);
		vec4 overlay = sampleAlbedo(0u, overlayUV, lod);
		m.albedo.rgb = mix(m.albedo.rgb, overlay.rgb * m.tint, overlay.a);
		m.tint = vec3(1);
		if (overlay.a > 0.5) {
			m.normalTex = textureLod(pt_atlas_normal, overlayUV, 0.0);
			m.specularTex = textureLod(pt_atlas_specular, overlayUV, 0.0);
		}
	} else if (hasSkinLayers(info)) {
		m.albedo = skinAlbedo(info, uv, m.albedo);
		m.tint = vec3(1);
	}
	if (tex != 0u && isCrystalBeam(info)) {
		m.tint = vec3((h.prim & 1) == 0 ? h.bary.x + h.bary.y : h.bary.x);
	}
	if (tex != 0u && (info.y & (MATERIAL_PARTICLE | 2u)) == 2u) {
		m.albedo.rgb = mix(vec3(1, 0, 0), m.albedo.rgb * m.tint, 178.0 / 255.0);
		m.tint = vec3(1);
	}
	m.tbn = mat3(T, B, ng);
	m.blockLight = tex == 0u && (info.y & MATERIAL_PARTICLE) == 0u ? int(info.y & 15u) : 0;
	m.layer = layerOf(info);
	m.flags = (info.y & (1u << 6)) != 0u ? PT_FLAG_EMISSIVE : 0;
	if (tex != 0u) m.flags |= PT_FLAG_ENTITY;
	materialKey = packUnorm4x8(vec4(m.albedo.rgb * m.tint, m.specularTex.r));
	dynamicSurface = e.packedUV == 0u;
	return pt_material(m);
}
