#ifndef PT_API_GLSL
#define PT_API_GLSL

#define PT_PI 3.14159265359

layout(set = 0, binding = 5, scalar) uniform PtFrameUBO {
	mat4  invViewProj;
	vec4  camPos;
	vec4  sunDir;
	vec4  moonDir;
	vec4  skyColor;
	vec4  sunsetColor;
	ivec4 gridOrigin;
	ivec4 gridDims;
	vec4  params;
	uvec4 resolution;
	uint64_t sectionsAddr;
	uint64_t cellLightsAddr;
	uint64_t gridCellsAddr;
	uint64_t reservedGridAddr;
	vec4  cloudA;
	vec4  cloudB;
	mat4 previousProjection;
	vec4 previousCamera;
	uint64_t surfacesAddr;
	uint64_t currentGiAddr;
	uint64_t previousGiAddr;
	uint frameIndex;
	uint64_t worldCacheAddr;
	uint64_t cacheUpdatesAddr;
	ivec4 cacheAnchorEpoch;
	uint64_t dynamicLightsAddr;
	uint dynamicLightCount;
	uint64_t currentSpecularAddr;
	uint64_t previousSpecularAddr;
	mat4 previousInverseProjection;
	uint64_t filteredDiffuseAddr;
	uint64_t filteredSpecularAddr;
	vec4 sunUv;
	uvec4 renderOptions;
	float skyLightScale;
	uint underwater;
	float starAngle;
	float waterFogStart;
	vec4 moonUv;
	uint64_t starsAddr;
	vec4 waterFog;
	vec2 waterWaveAnchor;
	uint64_t fogAddress;
	float cameraAltitude;
	uint fogLayout;
	uint64_t currentDiAddr;
	uint64_t previousDiAddr;
	uint64_t currentPathAddr;
	uint64_t previousPathAddr;
	vec4 endFlashUv;
	vec4 endFlashSky;
	vec4 jitter;
} pt;

#define PT_FLAG_EMISSIVE 1
#define PT_FLAG_ENTITY   2

struct PtMaterialInput {
	vec4 albedo;
	vec4 normalTex;
	vec4 specularTex;
	vec3 tint;
	mat3 tbn;
	int  blockLight;
	int  layer;
	int  flags;
};

struct PtSurface {
	vec3  albedo;
	float alpha;
	vec3  normal;
	float roughness;
	vec3  f0;
	float metallic;
	vec3  emission;
	float ao;
	float porosity;
	float sss;
};

float pt_saturate(float x) { return clamp(x, 0.0, 1.0); }
vec3 pt_srgb_to_linear(vec3 c) { return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)); }
vec3 pt_linear_to_srgb(vec3 c) { return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, c)); }
float pt_luminance(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

#endif
