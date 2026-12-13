vec3 pt_tonemap(vec3 hdr) {
	return pt_aces2_srgb(hdr * EXPOSURE);
}
