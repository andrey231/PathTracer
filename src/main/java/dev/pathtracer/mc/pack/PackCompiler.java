package dev.pathtracer.mc.pack;

import dev.pathtracer.core.shader.ShaderCompiler;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;

public final class PackCompiler {
	private PackCompiler() {}

	public static ByteBuffer compile(ShaderPack pack, Map<String, String> userOptions) {
		Map<String, String> defines = new LinkedHashMap<>();
		for (ShaderPack.Option option : pack.options.values()) {
			String value = option.normalize(userOptions.get(option.id()));
			defines.put(option.id(), value == null ? option.fallback() : value);
		}
		for (String entry : ShaderPack.ENTRY_POINTS) {
			if (!pack.entryPoints.containsKey(entry)) throw new ShaderCompiler.CompileException("pack.json: missing entry point \"" + entry + "\"");
		}
		try {
			String core = ShaderPack.classpath("/assets/pathtracer/shaders/core/trace.comp");
			return ShaderCompiler.compileCompute(core, "core/trace.comp", name -> {
				try {
					if (name.equals(pack.optionsFile)) return "";
					if (name.startsWith("pt/")) return ShaderPack.classpath("/assets/pathtracer/shaders/" + name);
					if (name.startsWith("pack/")) {
						String file = pack.entryPoints.get(name.substring(5));
						return file == null ? null : pack.read(file);
					}
					return pack.read(name);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			}, defines);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
