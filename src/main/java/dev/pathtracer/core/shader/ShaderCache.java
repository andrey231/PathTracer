package dev.pathtracer.core.shader;

import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Supplier;

final class ShaderCache {
	private static final int LIMIT = 16;
	private static final int MAX_BYTES = 16 * 1024 * 1024;

	private ShaderCache() {}

	static ByteBuffer load(Path directory, String source, String name, Map<String, String> defines, Supplier<ByteBuffer> compile) {
		MessageDigest hash = digest();
		add(hash, "v1-vulkan1.2-spv1.5-opt-performance-debug");
		add(hash, org.lwjgl.Version.getVersion());
		add(hash, name);
		add(hash, source);
		defines.forEach((key, value) -> {
			add(hash, key);
			add(hash, value);
		});

		Path file = directory.resolve(HexFormat.of().formatHex(hash.digest()) + ".spv");

		try {
			long size = Files.size(file);

			if (size >= 52 && size <= MAX_BYTES && size % 4 == 0) {
				byte[] bytes = Files.readAllBytes(file);
				hash.update(bytes, 32, bytes.length - 32);

				if (Arrays.equals(hash.digest(), Arrays.copyOf(bytes, 32))) {
					System.getLogger("pathtracer").log(System.Logger.Level.INFO, "Shader cache hit " + name);
					return MemoryUtil.memAlloc(bytes.length - 32).put(bytes, 32, bytes.length - 32).flip();
				}
			}
		} catch (IOException | SecurityException ignored) {}

		ByteBuffer code = compile.get();
		if (code.remaining() > MAX_BYTES - 32) return code;

		try {
			Files.createDirectories(directory);
			Path temp = Files.createTempFile(directory, "shader-", ".tmp");

			try {
				hash.update(code.duplicate());
				byte[] bytes = ByteBuffer.allocate(32 + code.remaining()).put(hash.digest()).put(code.duplicate()).array();
				Files.write(temp, bytes);
				Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} finally {
				Files.deleteIfExists(temp);
			}

			try (var files = Files.list(directory)) {
				var stale = files.filter(p -> p.getFileName().toString().matches("[0-9a-f]{64}[.]spv"))
						.sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed())
						.skip(LIMIT).toList();

				for (Path path : stale) {
					Files.deleteIfExists(path);
				}
			}
		} catch (IOException | SecurityException ignored) {}

		return code;
	}

	private static void add(MessageDigest hash, String value) {
		byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
		hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
		hash.update(bytes);
	}

	private static MessageDigest digest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
