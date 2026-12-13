package dev.pathtracer.mc;

public final class HdrDisplay {
	private static boolean available, active;
	private static float sdrWhite;

	private HdrDisplay() {}

	public static boolean available() { return available; }
	public static boolean active() { return active; }

	public static float updateSdrWhite(float value) {
		float white = Float.isFinite(value) && value > 0 ? value : 1.0f;
		if (Float.compare(sdrWhite, white) != 0) {
			sdrWhite = white;
			PathTracerClient.LOGGER.info("[pathtracer] HDR SDR white: {} nits", white * 80.0f);
		}
		return white;
	}

	public static void configured(boolean supported, boolean enabled) {
		if (active != enabled) PathTracerClient.LOGGER.info("[pathtracer] display output: {}", enabled ? "HDR scRGB" : "SDR");
		available = supported;
		active = enabled;
		if (!active) sdrWhite = 0;
	}
}
