package dev.agentbridge.tools;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.agentbridge.FrameScheduler;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.GraphicsPreset;
import net.minecraft.client.InactivityFpsLimit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.server.level.ParticleStatus;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

public final class OptionTools {
	private OptionTools() {}

	private record Opt<T>(Function<Options, OptionInstance<T>> instance, Function<JsonElement, T> parse, Function<T, Object> show) {}

	private static final Map<String, Opt<?>> OPTIONS = new LinkedHashMap<>();

	static {
		OPTIONS.put("render_distance", new Opt<>(Options::renderDistance, JsonElement::getAsInt, v -> v));
		OPTIONS.put("simulation_distance", new Opt<>(Options::simulationDistance, JsonElement::getAsInt, v -> v));

		OPTIONS.put("max_fps", new Opt<>(Options::framerateLimit, e -> e.getAsInt() <= 0 ? 260 : Math.min(260, e.getAsInt()), v -> v >= 260 ? "unlimited" : v));
		OPTIONS.put("vsync", new Opt<>(Options::enableVsync, JsonElement::getAsBoolean, v -> v));
		OPTIONS.put("inactivity_fps_limit", new Opt<>(Options::inactivityFpsLimit,
				e -> InactivityFpsLimit.valueOf(e.getAsString().toUpperCase(Locale.ROOT)), v -> v.name().toLowerCase(Locale.ROOT)));
		OPTIONS.put("cloud_status", new Opt<>(Options::cloudStatus,
				e -> CloudStatus.valueOf(e.getAsString().toUpperCase(Locale.ROOT)), v -> v.name().toLowerCase(Locale.ROOT)));
		OPTIONS.put("cloud_range", new Opt<>(Options::cloudRange, JsonElement::getAsInt, v -> v));
		OPTIONS.put("particles", new Opt<>(Options::particles,
				e -> ParticleStatus.valueOf(e.getAsString().toUpperCase(Locale.ROOT)), v -> v.name().toLowerCase(Locale.ROOT)));
		OPTIONS.put("entity_shadows", new Opt<>(Options::entityShadows, JsonElement::getAsBoolean, v -> v));
		OPTIONS.put("improved_transparency", new Opt<>(Options::improvedTransparency, JsonElement::getAsBoolean, v -> v));
		OPTIONS.put("ambient_occlusion", new Opt<>(Options::ambientOcclusion, JsonElement::getAsBoolean, v -> v));
		OPTIONS.put("vignette", new Opt<>(Options::vignette, JsonElement::getAsBoolean, v -> v));
		OPTIONS.put("mipmap_levels", new Opt<>(Options::mipmapLevels, JsonElement::getAsInt, v -> v));
		OPTIONS.put("biome_blend", new Opt<>(Options::biomeBlendRadius, JsonElement::getAsInt, v -> v));
		OPTIONS.put("fov", new Opt<>(Options::fov, JsonElement::getAsInt, v -> v));
		OPTIONS.put("gui_scale", new Opt<>(Options::guiScale, JsonElement::getAsInt, v -> v));
		OPTIONS.put("graphics_preset", new Opt<>(Options::graphicsPreset,
				e -> GraphicsPreset.valueOf(e.getAsString().toUpperCase(Locale.ROOT)), v -> v.name().toLowerCase(Locale.ROOT)));
	}

	public static void register() {
		ToolRegistry.register("get_options",
				"Current video/performance options: " + String.join(", ", OPTIONS.keySet()) + ", pause_on_lost_focus.",
				Schema.obj().build(), 10_000,
				args -> FrameScheduler.call(() -> ToolResult.of(snapshot())));

		ToolRegistry.register("set_option",
				"Set one option and apply it immediately (saved to options.txt). Names: " + String.join(", ", OPTIONS.keySet())
						+ ", pause_on_lost_focus. max_fps 0 or 260 = unlimited. Enum values: cloud_status off/fast/fancy, "
						+ "particles all/decreased/minimal, graphics_preset fast/fancy/fabulous, inactivity_fps_limit minimized/afk.",
				Schema.obj()
						.prop("name", "string", "Option name")
						.prop("value", "string", "New value (number, true/false or enum name)")
						.required("name", "value").build(),
				30_000,
				args -> {
					String name = args.requireStr("name");
					JsonElement value = args.raw("value");
					if (value == null) throw new Args.BadArgument("missing argument 'value'");
					return FrameScheduler.call(() -> {
						set(name, value);
						return null;
					}).thenCompose(v -> FrameScheduler.waitFrames(2)).thenCompose(v -> FrameScheduler.call(() -> ToolResult.of(snapshot())));
				});

		ToolRegistry.register("set_window_size",
				"Resize the game window (windowed mode) so frames are comparable between runs, e.g. 2560x1440. "
						+ "Waits until the main framebuffer has the new size.",
				Schema.obj().prop("width", "integer", "Width in pixels").prop("height", "integer", "Height in pixels")
						.required("width", "height").build(),
				30_000,
				args -> {
					int w = Math.max(320, args.integer("width", 1280)), h = Math.max(240, args.integer("height", 720));
					return FrameScheduler.call(() -> {
						Minecraft.getInstance().getWindow().setWindowed(w, h);
						return null;
					}).thenCompose(v -> FrameScheduler.waitUntil(() -> {
						var t = Minecraft.getInstance().gameRenderer.mainRenderTarget();
						return t.width == w && t.height == h;
					}, 20_000, "framebuffer " + w + "x" + h)).thenCompose(v -> FrameScheduler.waitFrames(2)).thenApply(v -> {
						JsonObject o = new JsonObject();
						o.addProperty("width", w);
						o.addProperty("height", h);
						return ToolResult.of(o);
					});
				});

		ToolRegistry.register("apply_graphics_preset",
				"Apply a vanilla graphics preset (fast, fancy, fabulous = maximum: render distance 32, fancy clouds, all particles), "
						+ "then optionally max_fps (0 = unlimited) and vsync.",
				Schema.obj()
						.enumProp("preset", "Preset", "fast", "fancy", "fabulous")
						.prop("max_fps", "integer", "Optional frame limit, 0 = unlimited")
						.prop("vsync", "boolean", "Optional vsync")
						.required("preset").build(),
				30_000,
				args -> {
					String preset = args.requireStr("preset");
					return FrameScheduler.call(() -> {
						set("graphics_preset", new com.google.gson.JsonPrimitive(preset));
						if (args.has("max_fps")) set("max_fps", args.raw("max_fps"));
						if (args.has("vsync")) set("vsync", args.raw("vsync"));
						return null;
					}).thenCompose(v -> FrameScheduler.waitFrames(2)).thenCompose(v -> FrameScheduler.call(() -> ToolResult.of(snapshot())));
				});
	}

	@SuppressWarnings("unchecked")
	private static <T> void set(String name, JsonElement value) {
		Options options = Minecraft.getInstance().options;
		if (name.equals("pause_on_lost_focus")) {
			options.pauseOnLostFocus = value.getAsBoolean();
		} else {
			Opt<T> opt = (Opt<T>) OPTIONS.get(name);
			if (opt == null) throw new Args.BadArgument("unknown option '" + name + "'");
			T parsed;
			try {
				parsed = opt.parse.apply(value);
			} catch (Exception e) {
				throw new Args.BadArgument("bad value for " + name + ": " + value);
			}
			opt.instance.apply(options).set(parsed);
		}
		options.save();
	}

	@SuppressWarnings("unchecked")
	private static JsonObject snapshot() {
		Options options = Minecraft.getInstance().options;
		JsonObject o = new JsonObject();
		for (var e : OPTIONS.entrySet()) {
			Opt<Object> opt = (Opt<Object>) e.getValue();
			Object shown = opt.show.apply(opt.instance.apply(options).get());
			if (shown instanceof Number n) o.addProperty(e.getKey(), n);
			else if (shown instanceof Boolean b) o.addProperty(e.getKey(), b);
			else o.addProperty(e.getKey(), String.valueOf(shown));
		}
		o.addProperty("pause_on_lost_focus", options.pauseOnLostFocus);
		o.addProperty("effective_render_distance", options.getEffectiveRenderDistance());
		return o;
	}
}
