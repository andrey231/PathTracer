#ifndef PT_SKY_LIGHT_PERCENT
#define PT_SKY_LIGHT_PERCENT 200
#endif
#ifndef PT_TONE_MAPPING
#define PT_TONE_MAPPING true
#endif

const float ptSkyLightScale = 0.01 * float(PT_SKY_LIGHT_PERCENT);
const bool ptToneMapping = bool(PT_TONE_MAPPING);

#ifndef PT_MAX_LIGHTS_PER_PIXEL
#define PT_MAX_LIGHTS_PER_PIXEL 64
#endif
#define PT_ALPHA_CUTOFF 0.1
#define MASK_TERRAIN 0x01
#define MASK_SCENE 0x03
#define MASK_PLAYER 0x08
#define MASK_REFLECTION (MASK_SCENE | MASK_PLAYER)
#define MASK_SHADOW MASK_REFLECTION
#define MASK_OVERLAY 0x04
#define MATERIAL_GLASS (1u << 20)
#define MATERIAL_WATER (1u << 21)
#define MATERIAL_PARTICLE (1u << 7)
#define MATERIAL_BUBBLE (1u << 25)
#define TERRAIN_FLAME (1u << 25)
#define MATERIAL_SUSPENDED_PARTICLE (1u << 30)
#define MATERIAL_TINTED_GLASS (1u << 22)
#define MATERIAL_STAINED_GLASS (1u << 23)
#define TERRAIN_GRASS_OVERLAY (1u << 24)
#define MATERIAL_NETHER_PORTAL (1u << 31)
#define OVERLAY_EPS 0.02

struct SectionEntry { uint64_t addr; uint quadCount; uint cutoutBase; uint transBase; uint packedUV; };
layout(buffer_reference, scalar) readonly buffer SectionTable { SectionEntry e[]; };
layout(buffer_reference, scalar) readonly buffer Positions { vec3 p[]; };
layout(buffer_reference, scalar) readonly buffer UVs { vec2 uv[]; };
layout(buffer_reference, scalar) readonly buffer PackedUVs { uint uv[]; };
layout(buffer_reference, scalar) readonly buffer QuadInfos { uvec2 q[]; };
struct PtLight { vec3 pos; float level; vec3 color; float pad; };
layout(buffer_reference, scalar) readonly buffer Lights { PtLight l[]; };
layout(buffer_reference, scalar) readonly buffer EntityBuckets { uint entries[]; };
layout(buffer_reference, scalar) readonly buffer Cells { uvec4 c[]; };
layout(buffer_reference, scalar) readonly buffer CellLights { uvec2 packedLights[]; };

SectionEntry section(int entry) { return SectionTable(pt.sectionsAddr).e[entry]; }

uint quadIndex(SectionEntry e, int geom, int prim) {
	uint base = geom == 0 ? 0u : (geom == 1 ? e.cutoutBase : e.transBase);
	return base + uint(prim >> 1);
}

ivec3 triCorners(int prim) { return (prim & 1) == 0 ? ivec3(0, 1, 2) : ivec3(0, 2, 3); }

vec2 readUV(SectionEntry e, uint vertex) {
	uint64_t address = e.addr + uint64_t(e.quadCount) * 48ul;
	if (e.packedUV != 0u) return unpackUnorm2x16(PackedUVs(address).uv[vertex]);
	return UVs(address).uv[vertex];
}
QuadInfos infoBuffer(SectionEntry e) {
	uint64_t stride = e.packedUV != 0u ? 64ul : 80ul;
	return QuadInfos(e.addr + uint64_t(e.quadCount) * stride);
}

vec2 hitUV(SectionEntry e, uint q, int prim, vec2 bary) {
	ivec3 c = triCorners(prim);
	return readUV(e, q * 4 + c.x) * (1.0 - bary.x - bary.y)
		+ readUV(e, q * 4 + c.y) * bary.x + readUV(e, q * 4 + c.z) * bary.y;
}

uint texId(uvec2 info) { return (info.y >> 8) & 0xFFFu; }
int layerOf(uvec2 info) { return int((info.y >> 4) & 3u); }
bool hasGrassOverlay(SectionEntry e, uvec2 info) {
	return e.packedUV != 0u && (info.y & TERRAIN_GRASS_OVERLAY) != 0u;
}

float primaryPixelAngle = 0.0;
float shadowPixelFootprint = 0.0;

float terrainLod(SectionEntry e, uint quad, int prim, vec3 direction, float footprint, vec3 edge1, vec3 edge2) {
	if (footprint < 0.025 || e.packedUV == 0u) return 0.0;
	int levels = textureQueryLevels(pt_atlas_albedo);
	if (levels <= 1) return 0.0;
	ivec3 corners = triCorners(prim);
	vec2 uv0 = readUV(e, quad * 4 + corners.x);
	vec2 uv1 = readUV(e, quad * 4 + corners.y);
	vec2 uv2 = readUV(e, quad * 4 + corners.z);
	vec2 size = vec2(textureSize(pt_atlas_albedo, 0));
	float density = max(length((uv1 - uv0) * size) / max(length(edge1), 0.001),
		length((uv2 - uv0) * size) / max(length(edge2), 0.001));
	vec3 normal = normalize(cross(edge1, edge2));
	float incidence = max(abs(dot(normal, direction)), 0.18);
	return clamp(log2(max(footprint * density * inversesqrt(incidence), 1.0)), 0.0, float(levels - 1));
}

vec4 sampleAlbedo(uint tex, vec2 uv, float lod) {
	if (tex == 0u) return textureLod(pt_atlas_albedo, uv, lod);
	return textureLod(pt_textures[nonuniformEXT((tex - 1u) * 3u)], uv, 0.0);
}

bool isCrystalBeam(uvec2 info) {
	return texId(info) != 0u && (info.y & (MATERIAL_PARTICLE | 15u)) == 1u;
}

bool hasSkinLayers(uvec2 info) {
	return texId(info) != 0u && (info.y & (MATERIAL_PARTICLE | 4u)) == 4u;
}

vec4 skinAlbedo(uvec2 info, vec2 uv, vec4 color) {
	uint count = info.x >> 30;
	for (uint i = 0u; i < count; ++i) {
		uint id = 1u + ((info.x >> (10u * i)) & 1023u);
		vec4 layer = sampleAlbedo(id, uv, 0.0);
		color.rgb = mix(color.rgb, layer.rgb, layer.a);
		color.a = mix(color.a, 1.0, layer.a);
	}
	return color;
}

float candidateAlpha(rayQueryEXT rq, float shadowFootprint, out uvec2 info, out float lod) {
	SectionEntry e = section(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false));
	int geom = rayQueryGetIntersectionGeometryIndexEXT(rq, false);
	int prim = rayQueryGetIntersectionPrimitiveIndexEXT(rq, false);
	uint q = quadIndex(e, geom, prim);
	info = infoBuffer(e).q[q];
	lod = 0.0;
	if (hasGrassOverlay(e, info)) return 1.0;
	vec2 uv = hitUV(e, q, prim, rayQueryGetIntersectionBarycentricsEXT(rq, false));
	uint tex = texId(info);
	float footprint = max(shadowFootprint, primaryPixelAngle * rayQueryGetIntersectionTEXT(rq, false));
	if (tex == 0u && footprint >= 0.025 && (info.y & MATERIAL_GLASS) == 0u) {
		Positions positions = Positions(e.addr);
		ivec3 corners = triCorners(prim);
		vec3 p = positions.p[q * 4 + corners.x];
		lod = terrainLod(e, q, prim, rayQueryGetWorldRayDirectionEXT(rq), footprint,
			positions.p[q * 4 + corners.y] - p, positions.p[q * 4 + corners.z] - p);
	}
	if (isCrystalBeam(info)) uv = fract(uv);
	vec4 color = sampleAlbedo(tex, uv, lod);
	if (hasSkinLayers(info)) return color.a == 1.0 ? 1.0 : skinAlbedo(info, uv, color).a;
	float a = color.a;

	return tex == 0u ? a : a * (float(info.x >> 24) / 255.0);
}

struct Hit { int entry; int geom; int prim; vec2 bary; float t; };

bool traceSegment(vec3 o, vec3 d, bool skipGlass, float limit, uint flags, uint mask, out Hit h) {
	rayQueryEXT rq;
	rayQueryInitializeEXT(rq, pt_scene, flags, mask, o, 0.0, d, limit);
	while (rayQueryProceedEXT(rq)) {
		if (rayQueryGetIntersectionTypeEXT(rq, false) == gl_RayQueryCandidateIntersectionTriangleEXT) {
			uvec2 info;
			float lod;
			float alpha = candidateAlpha(rq, 0.0, info, lod);
			bool glass = (info.y & MATERIAL_GLASS) != 0u;
			if (glass ? !skipGlass : alpha > mix(PT_ALPHA_CUTOFF, 0.38, clamp(lod * 0.5, 0.0, 1.0))) rayQueryConfirmIntersectionEXT(rq);
		}
	}
	if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT) return false;
	h.entry = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true);
	h.geom = rayQueryGetIntersectionGeometryIndexEXT(rq, true);
	h.prim = rayQueryGetIntersectionPrimitiveIndexEXT(rq, true);
	h.bary = rayQueryGetIntersectionBarycentricsEXT(rq, true);
	h.t = rayQueryGetIntersectionTEXT(rq, true);
	return true;
}

bool traceSegment(vec3 o, vec3 d, bool skipGlass, float limit, uint flags, out Hit h) {
	return traceSegment(o, d, skipGlass, limit, flags, MASK_SCENE, h);
}

uvec2 hitInfo(Hit hit) {
	SectionEntry e = section(hit.entry);
	return infoBuffer(e).q[quadIndex(e, hit.geom, hit.prim)];
}

bool traceSceneGeometry(vec3 origin, vec3 direction, uint mask, out Hit backdrop, out Hit glass) {
	glass.t = 0.0;
	if (!traceSegment(origin, direction, false, 8192.0, gl_RayFlagsNoneEXT, mask, backdrop)) return false;
	if ((hitInfo(backdrop).y & MATERIAL_GLASS) == 0u) return true;
	glass = backdrop;
	return traceSegment(origin, direction, true, 8192.0, gl_RayFlagsNoneEXT, mask, backdrop);
}

bool traceSceneGeometry(vec3 origin, vec3 direction, out Hit backdrop, out Hit glass) {
	return traceSceneGeometry(origin, direction, MASK_SCENE, backdrop, glass);
}

vec3 glassFilter(uvec2 info, float alpha, bool shadow) {
	vec3 transmission = vec3(0.98);
	if ((info.y & MATERIAL_STAINED_GLASS) != 0u) {
		vec3 dye = vec3((info.x >> 16) & 255u, (info.x >> 8) & 255u, info.x & 255u) / 255.0;
		transmission = mix(vec3(0.98), pt_srgb_to_linear(dye), 0.78);
	}
	if ((info.y & MATERIAL_TINTED_GLASS) != 0u) transmission = vec3(shadow ? 0.0 : 0.18);

	return sqrt(transmission) * mix(1.0, 0.50, clamp(alpha, 0.0, 1.0));
}

vec3 glassAlongRay(vec3 origin, vec3 direction, float farDistance) {
	rayQueryEXT rq;
	rayQueryInitializeEXT(rq, pt_scene, gl_RayFlagsNoOpaqueEXT, MASK_SCENE, origin, 0.0, direction, farDistance);
	vec3 transmission = vec3(1);
	while (rayQueryProceedEXT(rq)) {
		uvec2 info;
		float lod;
		float alpha = candidateAlpha(rq, 0.0, info, lod);
		if ((info.y & MATERIAL_GLASS) != 0u) transmission *= glassFilter(info, alpha, false);
	}
	return transmission;
}

bool traceOverlay(vec3 o, vec3 d, float tMax, out Hit h, out float alpha) {
	rayQueryEXT rq;
	rayQueryInitializeEXT(rq, pt_scene, gl_RayFlagsNoOpaqueEXT, MASK_OVERLAY, o, 0.0, d, tMax);
	float bestT = tMax;
	alpha = 0.0;
	while (rayQueryProceedEXT(rq)) {
		float t = rayQueryGetIntersectionTEXT(rq, false);
		if (t >= bestT) continue;
		uvec2 info;
		float lod;
		float a = candidateAlpha(rq, 0.0, info, lod);
		if ((info.y & (1u << 24)) != 0u || a <= 0.02) continue;
		bestT = t;
		alpha = a;
		rayQueryConfirmIntersectionEXT(rq);
	}
	if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT) return false;
	h.entry = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true);
	h.geom = rayQueryGetIntersectionGeometryIndexEXT(rq, true);
	h.prim = rayQueryGetIntersectionPrimitiveIndexEXT(rq, true);
	h.bary = rayQueryGetIntersectionBarycentricsEXT(rq, true);
	h.t = rayQueryGetIntersectionTEXT(rq, true);
	return true;
}
