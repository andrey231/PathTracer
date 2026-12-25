bool cloudFilled(ivec2 cell, out vec3 color) {
	ivec2 size = textureSize(pt_clouds, 0);
	vec4 t = texelFetch(pt_clouds, ivec2(((cell % size) + size) % size), 0);
	color = t.rgb;
	return t.a > 0.04;
}

bool traceClouds(vec3 o, vec3 d, float tMax, out float tHit, out vec3 n, out vec3 color) {
	int mode = int(pt.cloudA.w + 0.5);
	if (mode == 0) return false;
	float yb = pt.cloudA.z, thick = mode == 2 ? 4.0 : 0.0;
	float t0, t1;
	if (abs(d.y) < 1e-6) {
		if (o.y < yb || o.y > yb + thick) return false;
		t0 = 0.0;
		t1 = tMax;
	} else {
		float ta = (yb - o.y) / d.y, tb = (yb + thick - o.y) / d.y;
		t0 = max(min(ta, tb), 0.0);
		t1 = min(max(ta, tb), tMax);
	}
	float horiz = length(d.xz);
	if (horiz > 1e-6) t1 = min(t1, pt.cloudB.w / horiz);
	if (t0 > t1) return false;

	vec2 off = pt.cloudA.xy;
	vec3 p = o + d * t0;
	vec2 c = (p.xz + off) / 12.0;
	ivec2 cell = ivec2(floor(c));

	n = vec3(0.0, d.y > 0.0 ? -1.0 : 1.0, 0.0);
	if (thick == 0.0) {
		tHit = t0;
		return cloudFilled(cell, color);
	}
	vec2 dir = d.xz;
	ivec2 stp = ivec2(sign(dir));
	vec2 tDelta = vec2(abs(dir.x) > 1e-8 ? 12.0 / abs(dir.x) : 1e30, abs(dir.y) > 1e-8 ? 12.0 / abs(dir.y) : 1e30);
	vec2 next = vec2(cell + max(stp, ivec2(0))) * 12.0;
	vec2 tNext = vec2(abs(dir.x) > 1e-8 ? t0 + (next.x - (p.x + off.x)) / dir.x : 1e30,
					  abs(dir.y) > 1e-8 ? t0 + (next.y - (p.z + off.y)) / dir.y : 1e30);
	float t = t0;
	for (int i = 0; i < 160; i++) {
		if (cloudFilled(cell, color)) {
			tHit = t;
			return true;
		}
		if (tNext.x < tNext.y) {
			t = tNext.x;
			tNext.x += tDelta.x;
			cell.x += stp.x;
			n = vec3(-float(stp.x), 0.0, 0.0);
		} else {
			t = tNext.y;
			tNext.y += tDelta.y;
			cell.y += stp.y;
			n = vec3(0.0, 0.0, -float(stp.y));
		}
		if (t > t1) return false;
	}
	return false;
}
