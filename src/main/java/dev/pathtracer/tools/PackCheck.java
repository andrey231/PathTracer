package dev.pathtracer.tools;

import dev.pathtracer.mc.pack.PackCompiler;
import dev.pathtracer.mc.pack.ShaderPack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Map;

public final class PackCheck {
	public static void main(String[] args) throws Exception {
		ShaderPack pack = args.length > 0 ? ShaderPack.fromPath(Path.of(args[0])) : ShaderPack.builtin();
		long t0 = System.nanoTime();
		ByteBuffer spirv = PackCompiler.compile(pack, Map.of());

		try {
			FrameLayoutCheck.verify(spirv);
			System.out.printf("OK: pack '%s' -> %d bytes of SPIR-V in %d ms%n", pack.name, spirv.remaining(), (System.nanoTime() - t0) / 1_000_000);
		} finally {
			MemoryUtil.memFree(spirv);
		}
	}
}
