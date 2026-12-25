package dev.pathtracer.mc;

import dev.pathtracer.core.render.TraceRenderer;
import dev.pathtracer.mc.pack.PackCompiler;
import dev.pathtracer.mc.pack.ShaderPack;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

final class ShaderPreparation {
	private ShaderPreparation() {}

	record PreparedShader(ShaderPack pack, byte[] spirv, byte[] lut, byte[] hdrLut, String fallbackReason) {}

	static ShaderPack read(Path dir, String id) throws IOException {
		if (id.equals("builtin")) return ShaderPack.builtin();

		Path p = dir.resolve(id);
		if (!Files.exists(p)) p = dir.resolve(id + ".zip");
		if (!Files.exists(p)) {
			throw new IOException("pack not found: " + dir.resolve(id));
		}

		return ShaderPack.fromPath(p);
	}

	static CompletableFuture<PreparedShader> prepare(Path dir, Config config, String id, boolean initial, Executor executor) {
		return prepare(dir, config, id, initial, initial, executor);
	}

	static CompletableFuture<PreparedShader> prepare(Path dir, Config config, String id, boolean initial, boolean allowFallback, Executor executor) {
		var requested = new LinkedHashMap<>(config.optionsFor(id));
		var zip = new LinkedHashMap<>(config.optionsFor(id + ".zip"));
		var builtin = new LinkedHashMap<>(config.optionsFor("builtin"));

		return CompletableFuture.supplyAsync(() -> {
			byte[] lut = initial ? TraceRenderer.prepareLut(false) : null;
			byte[] hdrLut = initial ? TraceRenderer.prepareLut(true) : null;

			try {
				ShaderPack candidate = read(dir, id);
				return compile(candidate, candidate.id.equals(id) ? requested : zip, lut, hdrLut, null);
			} catch (Exception e) {
				if (!allowFallback || id.equals("builtin")) throw new CompletionException(e);

				try {
					return compile(ShaderPack.builtin(), builtin, lut, hdrLut, e.toString());
				} catch (Exception fallback) {
					fallback.addSuppressed(e);
					throw new CompletionException(fallback);
				}
			}
		}, executor);
	}

	static Path shaderCache() {
		return net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve(".cache/pathtracer/shaders");
	}

	private static PreparedShader compile(ShaderPack pack, Map<String, String> options, byte[] lut, byte[] hdrLut, String fallbackReason) {
		long started = System.nanoTime();
		ByteBuffer code = PackCompiler.compile(pack, options, shaderCache());

		try {
			byte[] spirv = new byte[code.remaining()];
			code.get(spirv);
			PathTracerClient.LOGGER.info("[pathtracer] prepared '{}' on the shader worker in {} ms",
					pack.name, (System.nanoTime() - started) / 1_000_000);
			return new PreparedShader(pack, spirv, lut, hdrLut, fallbackReason);
		} finally {
			MemoryUtil.memFree(code);
		}
	}
}
