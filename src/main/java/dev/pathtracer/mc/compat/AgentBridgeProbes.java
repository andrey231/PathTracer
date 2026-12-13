package dev.pathtracer.mc.compat;

import com.google.gson.JsonObject;
import dev.agentbridge.FrameScheduler;
import dev.agentbridge.tools.Schema;
import dev.agentbridge.tools.ToolRegistry;
import dev.agentbridge.tools.ToolResult;
import dev.pathtracer.mc.PathTracer;

public final class AgentBridgeProbes {
	private AgentBridgeProbes() {}

	public static void register() {
		ToolRegistry.register("pt_set_hdr", "Request HDR output for the next presentation frames.",
				Schema.obj().prop("enabled", "boolean", "Enable HDR").required("enabled").build(), 10_000,
				args -> FrameScheduler.call(() -> {
					var tracer = PathTracer.get();
					tracer.setHdrRequested(args.bool("enabled", true));
					return ToolResult.of(tracer.stats());
				}));

		ToolRegistry.register("pt_status",
				"Path tracer status: active/enabled, pack, sections/BLAS/lights/entity counts, and GPU memory in bytes "
						+ "(pathtracer_total, vanilla_total, process_vram_usage from VK_EXT_memory_budget, vram_budget, vram_total).",
				Schema.obj().build(), 10_000,
				args -> FrameScheduler.call(() -> ToolResult.of(PathTracer.get().stats())));

		ToolRegistry.register("pt_frame_benchmark",
				"Start or finish sampling individual world frames. Finish reports frame count, p99 and worst frame time in milliseconds.",
				Schema.obj().enumProp("action", "Measurement action", "start", "finish").required("action").build(), 10_000,
				args -> FrameScheduler.call(() -> {
					var tracer = PathTracer.get();
					return switch (args.requireStr("action")) {
						case "start" -> {
							tracer.startFrameBenchmark();
							yield ToolResult.of(new JsonObject());
						}
						case "finish" -> ToolResult.of(tracer.finishFrameBenchmark());
						default -> throw new IllegalArgumentException("Expected 'start' or 'finish'");
					};
				}));

		ToolRegistry.register("pt_set_enabled",
				"Turn path tracing on/off (same as F7) to compare with the vanilla renderer. Waits a few frames.",
				Schema.obj().prop("enabled", "boolean", "true = path tracing, false = vanilla").required("enabled").build(), 10_000,
				args -> {
					boolean on = args.bool("enabled", true);
					return FrameScheduler.call(() -> {
						PathTracer.get().setEnabled(on);
						return null;
					}).thenCompose(v -> FrameScheduler.waitFrames(3)).thenCompose(v -> FrameScheduler.call(() -> ToolResult.of(PathTracer.get().stats())));
				});

		ToolRegistry.register("pt_set_diffuse_gi",
				"Toggle the diffuse bounce while retaining the path tracer's direct lighting.",
				Schema.obj().prop("enabled", "boolean", "Enable the diffuse bounce").required("enabled").build(), 10_000,
				args -> FrameScheduler.call(() -> {
					var tracer = PathTracer.get();
					tracer.setDiffuseGi(args.bool("enabled", true));
					return ToolResult.of(tracer.stats());
				}));

		ToolRegistry.register("pt_set_gi_denoise",
				"Toggle GI denoising with the ray budget held constant.",
				Schema.obj().prop("enabled", "boolean", "Enable the spatial GI denoiser").required("enabled").build(), 10_000,
				args -> FrameScheduler.call(() -> {
					var tracer = PathTracer.get();
					tracer.setGiDenoise(args.bool("enabled", true));
					return ToolResult.of(tracer.stats());
				}));

		ToolRegistry.register("pt_set_ray_reconstruction", "Select driver Ray Reconstruction if the local NGX bridge is available.",
				Schema.obj().prop("enabled", "boolean", "Enable Ray Reconstruction").required("enabled").build(), 30_000,
				args -> FrameScheduler.call(() -> {
					PathTracer.get().setRayReconstruction(args.bool("enabled", true));
					return null;
				}).thenCompose(v -> FrameScheduler.waitFrames(3))
						.thenCompose(v -> FrameScheduler.call(() -> ToolResult.of(PathTracer.get().stats()))));

		ToolRegistry.register("pt_set_specular_gi",
				"Toggle traced reflections independently from diffuse GI.",
				Schema.obj().prop("enabled", "boolean", "Enable traced reflections").required("enabled").build(), 10_000,
				args -> FrameScheduler.call(() -> {
					var tracer = PathTracer.get();
					tracer.setSpecularGi(args.bool("enabled", true));
					return ToolResult.of(tracer.stats());
				}));

		ToolRegistry.register("pt_set_sky_light", "Set the active shader pack's diffuse sky illumination percentage and rebuild its pipeline.",
				Schema.obj().prop("percent", "integer", "100 to 300").required("percent").build(), 45_000,
				args -> FrameScheduler.call(() -> {
					var tracer = PathTracer.get();
					tracer.setSkyLightPercent(args.integer("percent", 200));
					return ToolResult.of(tracer.stats());
				}));

		ToolRegistry.register("pt_set_diffuse_bounces", "Select one or two diffuse bounces.",
				Schema.obj().prop("bounces", "integer", "1 or 2").required("bounces").build(), 10_000,
				args -> FrameScheduler.call(() -> {
					var tracer = PathTracer.get();
					tracer.setDiffuseBounces(args.integer("bounces", 2));
					return ToolResult.of(tracer.stats());
				}));

		ToolRegistry.register("pt_set_gi_options",
				"Select the world radiance cache and weighted light sampling independently.",
				Schema.obj().prop("cache", "boolean", "Enable the world cache").required("cache")
						.prop("sample_lights", "boolean", "Sample secondary local lights").required("sample_lights").build(), 10_000,
				args -> FrameScheduler.call(() -> {
					var tracer = PathTracer.get();
					tracer.setGiOptions(args.bool("cache", true), args.bool("sample_lights", true));
					return ToolResult.of(tracer.stats());
				}));

		ToolRegistry.register("pt_reload_pack",
				"Recompile the shader pack (same as F8). Compile errors appear in pt_status.pack_error and get_errors.",
				Schema.obj().build(), 30_000,
				args -> FrameScheduler.call(() -> {
					PathTracer.get().reloadPack();
					JsonObject o = PathTracer.get().stats();
					return ToolResult.of(o);
				}));
	}
}
