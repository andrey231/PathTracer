package dev.pathtracer.core.shader;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.lwjgl.util.shaderc.Shaderc.*;

public final class ShaderCompiler {
	public static final class CompileException extends RuntimeException {
		public CompileException(String msg) {
			super(msg);
		}
	}

	private static final Pattern INCLUDE = Pattern.compile("^\\s*#\\s*include\\s+[\"<]([^\">]+)[\">].*$");
	private static final int MAX_DEPTH = 16;

	public static ByteBuffer compileCompute(String source, String name, Function<String, String> includes, Map<String, String> defines) {
		return compileCompute(source, name, includes, defines, null);
	}

	public static ByteBuffer compileCompute(String source, String name, Function<String, String> includes,
			Map<String, String> defines, Path cache) {
		String expanded = expand(source, name, includes);
		if (cache == null) return compile(expanded, name, defines);

		return ShaderCache.load(cache, expanded, name, defines, () -> compile(expanded, name, defines));
	}

	public static String expand(String source, String name, Function<String, String> includes) {
		StringBuilder out = new StringBuilder(source.length() * 4);
		expand(source, name, includes, new HashSet<>(), out, 0);
		return out.toString();
	}

	private static void expand(String src, String file, Function<String, String> includes, Set<String> seen, StringBuilder out, int depth) {
		String[] lines = src.split("\r?\n", -1);
		for (int i = 0; i < lines.length; i++) {
			String line = lines[i];
			Matcher m = INCLUDE.matcher(line);
			if (m.matches()) {
				String inc = m.group(1);
				if (depth >= MAX_DEPTH) throw new CompileException(file + ":" + (i + 1) + ": include depth limit reached at \"" + inc + "\"");
				if (seen.add(inc)) {
					String text = includes.apply(inc);
					if (text == null) throw new CompileException(file + ":" + (i + 1) + ": include not found: \"" + inc + "\"");
					out.append("#line 1 \"").append(inc).append("\"\n");
					expand(text, inc, includes, seen, out, depth + 1);
					out.append("#line ").append(i + 2).append(" \"").append(file).append("\"\n");
				} else {
					out.append('\n');
				}
				continue;
			}
			out.append(line).append('\n');
		}
	}

	private static ByteBuffer compile(String source, String name, Map<String, String> defines) {
		long compiler = shaderc_compiler_initialize();
		long options = shaderc_compile_options_initialize();
		try {
			shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
			shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
			shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);
			shaderc_compile_options_set_generate_debug_info(options);
			for (var e : defines.entrySet()) shaderc_compile_options_add_macro_definition(options, e.getKey(), e.getValue());

			ByteBuffer encoded = MemoryUtil.memUTF8(source, false);
			long result;
			try (MemoryStack stack = MemoryStack.stackPush()) {
				result = shaderc_compile_into_spv(compiler, encoded, shaderc_compute_shader,
						stack.UTF8(name), stack.UTF8("main"), options);
			} finally {
				MemoryUtil.memFree(encoded);
			}
			try {
				if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
					throw new CompileException(shaderc_result_get_error_message(result));
				}
				ByteBuffer spv = shaderc_result_get_bytes(result);
				ByteBuffer copy = MemoryUtil.memAlloc(spv.remaining());
				copy.put(spv).flip();
				return copy;
			} finally {
				shaderc_result_release(result);
			}
		} finally {
			shaderc_compile_options_release(options);
			shaderc_compiler_release(compiler);
		}
	}
}
