layout(set = 0, binding = 0) uniform accelerationStructureEXT pt_scene;
layout(set = 0, binding = 1, rgba8) uniform writeonly image2D pt_output;
layout(set = 0, binding = 2) uniform sampler2D pt_atlas_albedo;
layout(set = 0, binding = 3) uniform sampler2D pt_atlas_normal;
layout(set = 0, binding = 4) uniform sampler2D pt_atlas_specular;
layout(set = 0, binding = 6) uniform sampler2D pt_clouds;
layout(set = 0, binding = 19) uniform sampler2D pt_caustics;
layout(set = 0, binding = 7) uniform sampler2D pt_textures[];

layout(set = 0, binding = 8) uniform sampler3D pt_aces_lut;
layout(set = 0, binding = 9, rgba16f) uniform writeonly image2D pt_precise_output;
layout(set = 0, binding = 11, rgba16f) uniform writeonly image2D rrColor;
layout(set = 0, binding = 12, rgba16f) uniform writeonly image2D rrDiffuse;
layout(set = 0, binding = 13, rgba16f) uniform writeonly image2D rrSpecular;
layout(set = 0, binding = 14, rgba16f) uniform writeonly image2D rrNormals;
layout(set = 0, binding = 15, r32f) uniform writeonly image2D rrDepth;
layout(set = 0, binding = 16, rgba16f) uniform writeonly image2D rrMotion;
layout(set = 0, binding = 17, r32f) uniform writeonly image2D rrSpecularDistance;
layout(set = 0, binding = 18, rgba16f) uniform readonly image2D rrOutput;
layout(set = 0, binding = 10) uniform sampler3D pt_hdr_lut;
vec3 pt_hdrInput;
bool pt_indirectSky = false;
layout(constant_id = 0) const int tracePass = 0;

vec3 pt_lut_coord(vec3 hdr, vec3 size) {
	vec3 shaper = log2(vec3(1.0) + clamp(hdr, 0.0, 1024.0) * 64.0) / log2(65537.0);
	return (shaper * (size - 1.0) + 0.5) / size;
}

vec3 pt_aces2_srgb(vec3 hdr) {
	pt_hdrInput = hdr;
	return textureLod(pt_aces_lut, pt_lut_coord(hdr, vec3(textureSize(pt_aces_lut, 0))), 0.0).rgb;
}
