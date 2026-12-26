const float MIRROR_ROUGHNESS = 0.035;

bool reflective(uvec4 guide, vec4 specular) {
	return guide.x != 0u && maxc(specular.rgb) > 0.005
		&& specular.a <= (maxc(specular.rgb) > 0.12 ? 0.85 : 0.60);
}

vec3 reflectionFresnel(vec3 f0, float cosine) {
	return f0 + (1.0 - f0) * pow(1.0 - clamp(cosine, 0.0, 1.0), 5.0);
}

float reflectionG1(float cosine, float alpha) {
	return (2.0 * cosine) / max(cosine + sqrt(alpha * alpha + (1.0 - alpha * alpha) * cosine * cosine), 1e-5);
}

vec3 reflectionBounce(vec3 pos, vec3 ng, PtSurface surface, ivec2 pixel, uint rng, bool mirror) {
	if ((pt.resolution.w & (FRAME_DIFFUSE_GI | FRAME_SECOND_BOUNCE)) != (FRAME_DIFFUSE_GI | FRAME_SECOND_BOUNCE)
			|| (rrProfile & 8u) != 0u || surface.metallic >= 1.0 || maxc(surface.albedo) <= 0.0) return vec3(0);

	vec3 n = surface.normal;
	vec3 tangent = normalize(cross(abs(n.y) < 0.99 ? vec3(0, 1, 0) : vec3(1, 0, 0), n));
	uint scramble = diffuseHash(uint(pixel.x) + 65537u * uint(pixel.y));
	vec2 offset = vec2(scramble >> 16, scramble & 65535u) * (1.0 / 65536.0);
	uint phase = tracePass == PASS_RESOLVE ? 0u : pt.frameIndex & 4095u;
	vec2 u = fract(offset + float(phase) * vec2(0.75487767, 0.56984029));
	float angle = 2.0 * PT_PI * u.y;
	vec3 axis = cos(angle) * tangent + sin(angle) * cross(n, tangent);
	vec3 wi = sqrt(u.x) * axis + sqrt(1.0 - u.x) * n;
	vec3 light = sampleBounce(pos, ng, surface, wi, rng);
	if (!mirror) return light;

	vec3 paired = -sqrt(1.0 - u.x) * axis + sqrt(u.x) * n;
	return 0.5 * (light + sampleBounce(pos, ng, surface, paired, diffuseHash(rng)));
}

struct MirrorGuides {
	float depth;
	vec3 normal;
	vec3 diffuse;
	vec4 specular;
	vec3 motionOffset;
};

MirrorGuides mirrorGuides;

mat3 mirrorTransform(vec3 n) {
	return mat3(1.0) - 2.0 * outerProduct(n, n);
}

vec3 traceReflection(vec3 origin, vec3 direction, vec3 weight, ivec2 pixel, uint rng, bool mirror,
		float pathDepth, vec3 mirrorNormal, out float hitDistance) {
	bool virtualView = pathDepth > 0.0;
	mat3 unfold = mirrorTransform(mirrorNormal);
	vec3 radiance = vec3(0);
	hitDistance = 8192.0;
	pt_indirectSky = false;
	for (int bounce = 0; bounce < 3; ++bounce) {
		Hit hit, glass;
		bool found = traceSceneGeometry(origin, direction, MASK_REFLECTION, hit, glass);
		float limit = found ? hit.t : 8192.0;
		float tCloud;
		vec3 cloudNormal, cloudColor;
		bool cloud = traceClouds(origin, direction, limit, tCloud, cloudNormal, cloudColor);
		if (cloud) limit = tCloud;
		if (glass.t > 0.0 && glass.t < limit) weight *= glassAlongRay(origin, direction, limit);
		if (bounce == 0) hitDistance = found && !cloud && section(hit.entry).packedUV == 0u ? -limit : limit;
		pathDepth += limit;
		if (virtualView && (cloud || !found)) {
			mirrorGuides.depth = pathDepth;
			mirrorGuides.normal = -unfold * direction;
			mirrorGuides.diffuse = vec3(1);
			mirrorGuides.specular = vec4(0, 0, 0, 1);
			mirrorGuides.motionOffset = cloud ? vec3(0) : -pt.previousCamera.xyz;
		}
		if (cloud) return radiance + weight * pt_cloud(cloudNormal, cloudColor * pt.cloudB.rgb);
		if (!found) return radiance + weight * pt_sky(direction);

		vec3 ng;
		uint material;
		bool dynamicSurface;
		PtSurface surface = readSurface(direction, hit, ng, material, dynamicSurface);
		vec3 pos = origin + direction * hit.t;
		bool water = (hitInfo(hit).y & MATERIAL_WATER) != 0u;
		vec3 normal = water ? ng : surface.normal;
		vec3 f0 = water ? vec3(0.02) : surface.f0;
		bool reflectAgain = (water || surface.roughness <= MIRROR_ROUGHNESS) && maxc(f0) > 0.005;
		vec3 fresnel = reflectAgain ? reflectionFresnel(f0, -dot(direction, normal)) : vec3(0);
		if (virtualView) {
			mirrorGuides.depth = pathDepth;
			mirrorGuides.normal = unfold * normal;
			mirrorGuides.diffuse = surface.albedo * (1.0 - surface.metallic) * (1.0 - f0) * surface.ao;
			mirrorGuides.specular = vec4(f0, surface.roughness);
			mirrorGuides.motionOffset = vec3(0);
			if (dynamicSurface && pt.previousCamera.w > 0.0) {
				vec3 relative = pos - pt.camPos.xyz + pt.previousCamera.xyz;
				mirrorGuides.motionOffset = unfold * (previousEntityPosition(hit) - relative);
			}
			if (water || maxc(f0) < 0.5) virtualView = false;
			else unfold = unfold * mirrorTransform(normal);
		}
		vec3 light = directLight(surface, ng, pos, direction, false, false,
			!mirror && (pt.resolution.w & FRAME_SAMPLE_GI_LIGHTS) != 0u, rng, false);
		light += entityLighting(surface, ng, pos, direction, false);
		light += reflectionBounce(pos, ng, surface, pixel, rng, mirror);
		radiance += weight * light * (water ? 1.0 - fresnel : vec3(1));
		weight *= fresnel;
		if (maxc(weight) < 0.001) break;
		direction = reflect(direction, normal);
		if (dot(ng, direction) <= 0.0) break;
		origin = pos + ng * 0.002;
	}
	return radiance;
}

vec3 traceSpecular(uvec4 guide, vec4 specular, vec3 viewRay, ivec2 pixel, uint rng, bool mirror, out float hitDistance) {
	hitDistance = 0.0;
	vec3 ng = normalize(unpackSnorm4x8(guide.y).xyz);
	vec3 ns = normalize(unpackSnorm4x8(guide.z).xyz);
	vec3 wo = -viewRay;
	float nv = dot(ns, wo);
	if (nv <= 0.0) return vec3(0);
	vec3 h = ns;
	if (!mirror) {
		float u = randomLight(rng), angle = 2.0 * PT_PI * randomLight(rng);
		float cosine = sqrt((1.0 - u) / (1.0 + (specular.a * specular.a - 1.0) * u));
		float sine = sqrt(max(0.0, 1.0 - cosine * cosine));
		vec3 t = normalize(cross(abs(ns.y) < 0.99 ? vec3(0, 1, 0) : vec3(1, 0, 0), ns));
		h = cosine * ns + sine * (cos(angle) * t + sin(angle) * cross(ns, t));
	}
	float vh = dot(wo, h);
	vec3 wi = reflect(viewRay, h);
	float nl = dot(ns, wi);
	if (vh <= 0.0 || nl <= 0.0 || dot(ng, wi) <= 0.0) return vec3(0);
	vec3 weight = reflectionFresnel(specular.rgb, vh);
	if (!mirror) {

		float pdfRatio = reflectionG1(nl, specular.a) * reflectionG1(nv, specular.a)
			* vh / max(nv * dot(ns, h), 1e-5);
		weight *= min(pdfRatio, 8.0);
	}
	vec3 origin = pt.camPos.xyz + viewRay * uintBitsToFloat(guide.x) + ng * 0.002;
	bool virtualView = mirror && (pt.resolution.w & FRAME_RR_MOTION) != 0u && (guide.z >> 24) == 0u
		&& maxc(specular.rgb) > 0.5 && (guide.y >> 24) < 32u;
	return traceReflection(origin, wi, weight, pixel, rng, mirror, virtualView ? uintBitsToFloat(guide.x) : 0.0, ns, hitDistance);
}

bool compatibleSpecularHit(float a, float b) {
	if (min(a, b) <= 0.0) return a == b;
	return abs(a - b) <= max(0.35, 0.25 * min(a, b));
}

void gatherSpecular(ivec2 hp, ivec2 halfSize) {
	int index = pixelIndex(hp, halfSize.x);
	ivec2 pixel = diffuseSamplePixel(hp, pt.frameIndex);
	SurfacePixel surface = SurfacePixels(pt.surfacesAddr).pixels[pixelIndex(pixel, int(pt.resolution.x))];
	uvec4 guide = surface.reflection;
	vec4 material = unpackUnorm4x8(guide.w);
	DiffusePixel result = DiffusePixel(vec4(0), uvec4(0));
	if (reflective(guide, material) && material.a > MIRROR_ROUGHNESS) {
		vec3 ray = cameraDirection(pixel);
		float depth = uintBitsToFloat(guide.x);
		float hitDistance;
		vec3 value = traceSpecular(guide, material, ray, pixel, diffuseHash(uint(index) ^ diffuseHash(pt.frameIndex + 193u)),
			false, hitDistance);
		uint normal = guide.z & 0xFFFFFFu;
		float count = 1.0;
		if (pt.previousCamera.w > 0.0 && surface.diffuse.a > 0.0 && hitDistance >= 0.0) {
			vec3 previousRelative = ray * depth + pt.previousCamera.xyz;
			vec4 clip = pt.previousProjection * vec4(previousRelative, 1);
			vec2 uv = clip.xy / max(clip.w, 1e-5) * 0.5 + 0.5;
			if (clip.w > 0.0 && all(greaterThanEqual(uv, vec2(0))) && all(lessThan(uv, vec2(1)))) {
				ivec2 prev = min(ivec2(uv * vec2(pt.resolution.xy) - pt.jitter.zw) / 2, halfSize - 1);
				DiffusePixel old = DiffusePixels(pt.previousSpecularAddr).pixels[pixelIndex(prev, halfSize.x)];
				float oldDistance = uintBitsToFloat(old.guides.w);
				float previousDepth = length(previousRelative);
				if (old.radianceCount.a > 0.0 && old.guides.y == normal && old.guides.z == guide.w
						&& compatibleSpecularHit(hitDistance, oldDistance)
						&& abs(previousDepth - uintBitsToFloat(old.guides.x)) < min(0.25, 0.035 + 0.004 * depth)) {
					count = min(6.0, old.radianceCount.a + 1.0);
					value = mix(old.radianceCount.rgb, value, 1.0 / count);
				}
			}
		}
		result = DiffusePixel(vec4(value, count), uvec4(guide.x, normal, guide.w, floatBitsToUint(hitDistance)));
	}
	DiffusePixels(pt.currentSpecularAddr).pixels[index] = result;
}

vec3 resolveSpecular(SurfacePixel surface, ivec2 pixel, ivec2 halfSize, inout vec3 base) {
	uvec4 guide = surface.reflection;
	vec4 material = unpackUnorm4x8(guide.w);
	if (!reflective(guide, material)) return vec3(0);
	vec3 ray = cameraDirection(pixel);
	vec3 n = unpackSnorm4x8(guide.z).xyz;
	float overlay = float(guide.y >> 24) / 255.0;
	if ((guide.z >> 24) != 0u) base *= 1.0 - (1.0 - overlay) * reflectionFresnel(material.rgb, dot(n, -ray));
	if (material.a <= MIRROR_ROUGHNESS) {
		float distance;
		uint seed = diffuseHash(uint(guide.x) ^ guide.y ^ guide.z);
		return (1.0 - overlay) * traceSpecular(guide, material, ray, pixel, seed, true, distance);
	}

	float depth = uintBitsToFloat(guide.x);
	DiffusePixels gathered = DiffusePixels(pt.currentSpecularAddr);
	ivec2 center = pixel / 2;
	DiffusePixel centerSample = gathered.pixels[pixelIndex(center, halfSize.x)];
	bool hasCenter = centerSample.radianceCount.a > 0.0 && centerSample.guides.z == guide.w;
	float centerDistance = uintBitsToFloat(centerSample.guides.w);
	SpatialMoments stats = SpatialMoments(vec3(0), 0.0, vec2(0), 0.0, 0.0, vec3(0), 0u);
	for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
		ivec2 hp = center + ivec2(x, y);
		if (any(lessThan(hp, ivec2(0))) || any(greaterThanEqual(hp, halfSize))) continue;
		DiffusePixel samplePixel = gathered.pixels[pixelIndex(hp, halfSize.x)];
		if (samplePixel.radianceCount.a == 0.0 || samplePixel.guides.z != guide.w) continue;
		if (dot(n, unpackSnorm4x8(samplePixel.guides.y).xyz) < 0.93) continue;
		float sampleDepth = uintBitsToFloat(samplePixel.guides.x);
		float tolerance = min(0.35, 0.05 + depth * 0.006);
		if (abs(sampleDepth - depth) >= tolerance) continue;
		float sampleDistance = uintBitsToFloat(samplePixel.guides.w);
		if (hasCenter && any(notEqual(hp, center)) && !compatibleSpecularHit(centerDistance, sampleDistance)) continue;
		vec2 delta = vec2(pixel - diffuseSamplePixel(hp, pt.frameIndex));
		float weight = (1.0 - abs(sampleDepth - depth) / tolerance) / (1.0 + dot(delta, delta));
		vec3 sampleValue = giDenoiseEnabled()
			? FilteredGi(pt.filteredSpecularAddr).pixels[pixelIndex(hp, halfSize.x)].rgb : samplePixel.radianceCount.rgb;
		addSpatialSample(stats, sampleValue, weight);
	}
	return stats.weight > 0.0 ? (1.0 - overlay) * stats.sum / stats.weight : vec3(0);
}
