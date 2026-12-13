package dev.agentbridge.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agentbridge.FrameScheduler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.FileUtil;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

public final class WorldTools {
	private WorldTools() {}

	public static void register() {
		ToolRegistry.register("list_worlds",
				"Singleplayer worlds in the saves folder (folder names, usable with load_world).",
				Schema.obj().build(), 10_000,
				args -> FrameScheduler.call(() -> {
					JsonArray arr = new JsonArray();
					Path base = Minecraft.getInstance().getLevelSource().getBaseDir();
					try (Stream<Path> s = Files.list(base)) {
						s.filter(p -> Files.isRegularFile(p.resolve("level.dat"))).sorted().forEach(p -> arr.add(p.getFileName().toString()));
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
					JsonObject o = new JsonObject();
					o.add("worlds", arr);
					return ToolResult.of(o);
				}));

		ToolRegistry.register("create_world",
				"Create a new singleplayer world and enter it, bypassing the menus. Must be called outside a world "
						+ "(use leave_world first). Waits until the world is ready unless wait=false.",
				Schema.obj()
						.prop("name", "string", "World name (default test_<time>)")
						.prop("seed", "string", "Seed: number or text (default random)")
						.enumProp("preset", "World type (default normal)", "normal", "flat", "large_biomes", "amplified", "single_biome_surface")
						.enumProp("game_mode", "Game mode (default creative)", "creative", "survival", "adventure", "spectator")
						.enumProp("difficulty", "Difficulty (default peaceful)", "peaceful", "easy", "normal", "hard")
						.prop("cheats", "boolean", "Allow commands (default true; needed for set_camera and run_command)")
						.prop("structures", "boolean", "Generate structures (default true)")
						.prop("wait", "boolean", "Wait until the world is ready (default true)")
						.build(),
				300_000,
				args -> {
					String name = args.str("name", "test_" + System.currentTimeMillis() / 1000);
					CompletableFuture<JsonObject> created = FrameScheduler.call(() -> createWorld(args, name));
					if (!args.bool("wait", true)) return created.thenApply(ToolResult::of);
					return created.thenCompose(o -> FrameScheduler.waitUntil(StateTools::worldReady, 240_000, "world_ready")
							.thenApply(v -> ToolResult.of(o)));
				});

		ToolRegistry.register("load_world",
				"Open an existing singleplayer world by folder name (see list_worlds). Waits until it is ready unless wait=false.",
				Schema.obj()
						.prop("name", "string", "World folder name")
						.prop("wait", "boolean", "Wait until the world is ready (default true)")
						.required("name").build(),
				300_000,
				args -> {
					String name = args.requireStr("name");
					CompletableFuture<Void> started = FrameScheduler.call(() -> {
						Minecraft mc = Minecraft.getInstance();
						if (mc.level != null) throw new IllegalStateException("already in a world; call leave_world first");
						if (!Files.isRegularFile(mc.getLevelSource().getBaseDir().resolve(name).resolve("level.dat")))
							throw new Args.BadArgument("no world folder '" + name + "'");
						mc.createWorldOpenFlows().openWorld(name, () -> mc.gui.setScreen(new TitleScreen()));
						return null;
					});
					JsonObject o = new JsonObject();
					o.addProperty("name", name);
					if (!args.bool("wait", true)) return started.thenApply(v -> ToolResult.of(o));
					return started.thenCompose(v -> FrameScheduler.waitUntil(StateTools::worldReady, 240_000, "world_ready"))
							.thenApply(v -> ToolResult.of(o));
				});

		ToolRegistry.register("leave_world",
				"Save and quit to the title screen (same as Pause > Save and Quit). Waits until the title screen is shown.",
				Schema.obj().build(), 120_000,
				args -> FrameScheduler.call(() -> {
					Minecraft mc = Minecraft.getInstance();
					if (mc.level == null) return false;
					mc.disconnectFromWorld(ClientLevel.DEFAULT_QUIT_MESSAGE);
					return true;
				}).thenCompose(left -> FrameScheduler.waitUntil(() -> StateTools.screenName().equals("title"), 110_000, "title screen")
						.thenApply(v -> {
							JsonObject o = new JsonObject();
							o.addProperty("left_world", left);
							return ToolResult.of(o);
						})));

		ToolRegistry.register("quit_game",
				"Close the game (saves the world first if one is open). The bridge stops responding afterwards.",
				Schema.obj().build(), 10_000,
				args -> FrameScheduler.call(() -> {
					Minecraft.getInstance().stop();
					return ToolResult.ok();
				}));
	}

	private static JsonObject createWorld(Args args, String name) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level != null) throw new IllegalStateException("already in a world; call leave_world first");
		GameType mode = GameType.byName(args.str("game_mode", "creative"), GameType.CREATIVE);
		Difficulty difficulty = Difficulty.byName(args.str("difficulty", "peaceful"));
		if (difficulty == null) difficulty = Difficulty.PEACEFUL;
		boolean cheats = args.bool("cheats", true);
		long seed = parseSeed(args.str("seed", null));
		String preset = args.str("preset", "normal");
		ResourceKey<net.minecraft.world.level.levelgen.presets.WorldPreset> presetKey =
				ResourceKey.create(Registries.WORLD_PRESET, Identifier.withDefaultNamespace(preset));

		LevelSettings settings = new LevelSettings(name, mode,
				new LevelSettings.DifficultySettings(difficulty, false, false), cheats, WorldDataConfiguration.DEFAULT);
		WorldOptions options = new WorldOptions(seed, args.bool("structures", true), false);
		String folder;
		try {
			folder = FileUtil.findAvailableName(mc.getLevelSource().getBaseDir(), name, "");
		} catch (Exception e) {
			throw new RuntimeException("cannot pick a folder name for '" + name + "'", e);
		}
		mc.createWorldOpenFlows().createFreshLevel(folder, settings, options,
				registries -> registries.lookupOrThrow(Registries.WORLD_PRESET).getOrThrow(presetKey).value().createWorldDimensions(),
				new TitleScreen());
		JsonObject o = new JsonObject();
		o.addProperty("name", name);
		o.addProperty("folder", folder);
		o.addProperty("seed", seed);
		o.addProperty("preset", preset);
		o.addProperty("game_mode", mode.getName());
		o.addProperty("cheats", cheats);
		return o;
	}

	private static long parseSeed(String s) {
		if (s == null || s.isBlank()) return WorldOptions.randomSeed();
		try {
			return Long.parseLong(s.trim());
		} catch (NumberFormatException e) {
			return s.hashCode();
		}
	}
}
