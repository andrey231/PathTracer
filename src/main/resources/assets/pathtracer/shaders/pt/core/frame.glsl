struct SurfacePixel {
	vec4 directDepth;
	uvec4 guides;
	vec4 diffuse;
	uvec4 reflection;
};
struct DiffusePixel {
	vec4 radianceCount;
	uvec4 guides;
};
layout(buffer_reference, std430) buffer SurfacePixels { SurfacePixel pixels[]; };
layout(buffer_reference, std430) buffer DiffusePixels { DiffusePixel pixels[]; };
layout(buffer_reference, std430) buffer FilteredGi { vec4 pixels[]; };

vec3 cameraDirectionAt(ivec2 pixel, mat4 inverseProjection, vec2 jitter) {
	vec2 ndc = (vec2(pixel) + 0.5 + jitter) / vec2(pt.resolution.xy) * 2.0 - 1.0;
	vec4 p = inverseProjection * vec4(ndc, 0.5, 1.0);
	return normalize(p.xyz / p.w);
}

vec3 cameraDirection(ivec2 pixel) { return cameraDirectionAt(pixel, pt.invViewProj, pt.jitter.xy); }
bool giDenoiseEnabled() { return (pt.resolution.w & FRAME_GI_DENOISE) != 0u; }

int pixelIndex(ivec2 pixel, int width) { return pixel.y * width + pixel.x; }
