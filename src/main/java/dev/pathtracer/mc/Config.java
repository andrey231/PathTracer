package dev.pathtracer.mc;

import dev.pathtracer.core.render.DlssMode;
import dev.pathtracer.mc.pack.ShaderPack;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

public final class Config {
	public enum Denoiser {
		OFF, BUILTIN, NVIDIA
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	public boolean enabled = true;
	public boolean diffuseGi = true;
	public DlssMode dlss = DlssMode.DLAA;
	public boolean halfResRrGi = false;
	public int diffuseRays = 4;
	public int diffuseBounces = 2;
	private Integer skyLightPercent;
	private Boolean toneMapping;
	public boolean specularGi = true;

	public Denoiser denoiser;
	public boolean worldGiCache = true;
	public boolean sampleGiLights = true;
	public boolean hdr;
	public Reflex.Mode reflex = Reflex.Mode.OFF;

	public String pack = "builtin";

	private Map<String, String> packOptions;
	private Map<String, Map<String, String>> shaderPackOptions = new LinkedHashMap<>();

	public Map<String, String> optionsFor(String id) {
		Map<String, String> values = shaderPackOptions.get(id);
		if (values == null && id.endsWith(".zip")) values = shaderPackOptions.get(id.substring(0, id.length() - 4));
		return values == null ? Map.of() : values;
	}

	String effectiveOption(ShaderPack pack, String key, String fallback) {
		if (pack == null) return fallback;

		var option = pack.options.get(key);
		if (option == null) return fallback;

		String value = option.normalize(optionsFor(pack.id).get(key));
		return value == null ? option.fallback() : value;
	}

	public void putOptions(String id, Map<String, String> values) {
		shaderPackOptions.put(id, new LinkedHashMap<>(values));
	}

	public static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("pathtracer.json");
	}

	public static Config load() {
		Path f = file();
		try {
			if (Files.isRegularFile(f)) {
				var json = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), com.google.gson.JsonObject.class);
				Config c = GSON.fromJson(json, Config.class);
				if (c != null) {
					if (!json.has("denoiser") && (json.has("giDenoise") || json.has("rayReconstruction"))) {
						boolean nvidia = !json.has("rayReconstruction") || json.get("rayReconstruction").getAsBoolean();
						boolean builtin = !json.has("giDenoise") || json.get("giDenoise").getAsBoolean();
						c.denoiser = nvidia ? Denoiser.NVIDIA : builtin ? Denoiser.BUILTIN : Denoiser.OFF;
					}
					if (c.shaderPackOptions == null) c.shaderPackOptions = new LinkedHashMap<>();
					if (c.packOptions != null) {
						c.shaderPackOptions.putIfAbsent(c.pack == null ? "builtin" : c.pack, c.packOptions);
						c.packOptions = null;
					}
					if (c.skyLightPercent != null || c.toneMapping != null) {
						var builtin = new LinkedHashMap<>(c.optionsFor("builtin"));
						if (c.skyLightPercent != null) builtin.putIfAbsent("PT_SKY_LIGHT_PERCENT",
								Integer.toString(Math.clamp(c.skyLightPercent, 100, 300)));
						if (c.toneMapping != null) builtin.putIfAbsent("PT_TONE_MAPPING", c.toneMapping.toString());
						c.putOptions("builtin", builtin);
						c.skyLightPercent = null;
						c.toneMapping = null;
					}
					return c;
				}
			}
		} catch (Exception e) {
			PathTracerClient.LOGGER.warn("Failed to read {}, using defaults", f, e);
		}
		Config c = new Config();
		c.save();
		return c;
	}

	public void save() {
		try {
			Files.createDirectories(file().getParent());
			Files.writeString(file(), GSON.toJson(this), StandardCharsets.UTF_8);
		} catch (IOException e) {
			PathTracerClient.LOGGER.warn("Failed to write {}", file(), e);
		}
	}
}
