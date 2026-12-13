package dev.agentbridge.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.agentbridge.FrameScheduler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

public final class StateTools {
	private StateTools() {}

	public static void register() {
		ToolRegistry.register("get_state",
				"Where the game is right now: screen (title, world_select, create_world, loading, loading_resources, in_game, pause, chat, "
						+ "inventory, options, death, disconnected, other), whether a world is loaded and ready, paused, window focus, fps.",
				Schema.obj().build(), 10_000,
				args -> FrameScheduler.call(() -> ToolResult.of(state())));

		ToolRegistry.register("get_player",
				"Player position, rotation (yaw/pitch, degrees), eye position, dimension, game mode, health, flying, and what the crosshair points at.",
				Schema.obj().build(), 10_000,
				args -> FrameScheduler.call(() -> ToolResult.of(player())));

		ToolRegistry.register("get_world",
				"Loaded world: name, seed, game/day time, weather, render distance, loaded chunks, compiled chunk sections.",
				Schema.obj().build(), 10_000,
				args -> FrameScheduler.call(() -> ToolResult.of(world())));

		ToolRegistry.register("get_client",
				"Client info: game version, graphics backend and GPU, window size, fps, loaded mods.",
				Schema.obj().build(), 10_000,
				args -> FrameScheduler.call(() -> ToolResult.of(client())));
	}

	public static String screenName() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gui.overlay() instanceof LoadingOverlay) return "loading_resources";
		Screen s = mc.gui.screen();
		if (s == null) return mc.level != null && mc.player != null ? "in_game" : "none";
		if (s instanceof TitleScreen) return "title";
		if (s instanceof SelectWorldScreen) return "world_select";
		if (s instanceof CreateWorldScreen) return "create_world";
		if (s instanceof LevelLoadingScreen || s instanceof GenericMessageScreen || s instanceof ProgressScreen || s instanceof ConnectScreen)
			return "loading";
		if (s instanceof PauseScreen) return "pause";
		if (s instanceof ChatScreen) return "chat";
		if (s instanceof AbstractContainerScreen<?>) return "inventory";
		if (s instanceof DeathScreen) return "death";
		if (s instanceof DisconnectedScreen) return "disconnected";
		if (s instanceof OptionsScreen || s.getClass().getPackageName().endsWith(".options")) return "options";
		return "other";
	}

	public static boolean inWorld() {
		Minecraft mc = Minecraft.getInstance();
		return mc.level != null && mc.player != null;
	}

	public static boolean worldReady() {
		Minecraft mc = Minecraft.getInstance();
		if (!inWorld()) return false;
		String screen = screenName();
		if (screen.equals("loading") || screen.equals("loading_resources")) return false;
		LocalPlayer p = mc.player;
		return mc.level.getChunkSource().hasChunk(SectionPos.blockToSectionCoord(p.getBlockX()), SectionPos.blockToSectionCoord(p.getBlockZ()));
	}

	public static JsonObject state() {
		Minecraft mc = Minecraft.getInstance();
		JsonObject o = new JsonObject();
		o.addProperty("screen", screenName());
		Screen s = mc.gui.screen();
		o.addProperty("screen_class", s == null ? null : s.getClass().getName());
		o.addProperty("screen_title", s == null ? null : s.getTitle().getString());
		o.addProperty("in_world", inWorld());
		o.addProperty("world_ready", worldReady());
		o.addProperty("chunks_rendered", inWorld() && mc.levelRenderer.hasRenderedAllSections());
		o.addProperty("singleplayer", mc.getSingleplayerServer() != null);
		o.addProperty("paused", mc.isPaused());
		o.addProperty("window_focused", mc.isWindowActive());
		o.addProperty("hud_hidden", mc.gui.hud.isHidden());
		o.addProperty("fps", mc.getFps());
		o.addProperty("frame", FrameScheduler.frame());
		return o;
	}

	public static JsonObject player() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		JsonObject o = new JsonObject();
		if (p == null || mc.level == null) {
			o.addProperty("in_world", false);
			return o;
		}
		o.addProperty("in_world", true);
		o.addProperty("x", p.getX());
		o.addProperty("y", p.getY());
		o.addProperty("z", p.getZ());
		o.addProperty("eye_y", p.getEyeY());
		o.addProperty("yaw", p.getYRot());
		o.addProperty("pitch", p.getXRot());
		o.addProperty("dimension", mc.level.dimension().identifier().toString());
		o.addProperty("game_mode", mc.gameMode == null ? null : mc.gameMode.getPlayerMode().getName());
		o.addProperty("health", p.getHealth());
		o.addProperty("food", p.getFoodData().getFoodLevel());
		o.addProperty("flying", p.getAbilities().flying);
		o.addProperty("on_ground", p.onGround());
		BlockPos below = p.blockPosition().below();
		o.addProperty("block_below", BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(below).getBlock()).toString());
		o.add("looking_at", hit(mc));
		return o;
	}

	private static JsonObject hit(Minecraft mc) {
		HitResult h = mc.hitResult;
		JsonObject o = new JsonObject();
		if (h == null || h.getType() == HitResult.Type.MISS) {
			o.addProperty("type", "miss");
			return o;
		}
		if (h instanceof BlockHitResult b) {
			o.addProperty("type", "block");
			o.addProperty("x", b.getBlockPos().getX());
			o.addProperty("y", b.getBlockPos().getY());
			o.addProperty("z", b.getBlockPos().getZ());
			o.addProperty("face", b.getDirection().getName());
			o.addProperty("block", BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(b.getBlockPos()).getBlock()).toString());
		} else if (h instanceof EntityHitResult e) {
			o.addProperty("type", "entity");
			o.addProperty("entity", BuiltInRegistries.ENTITY_TYPE.getKey(e.getEntity().getType()).toString());
		}
		return o;
	}

	public static JsonObject world() {
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		JsonObject o = new JsonObject();
		if (level == null) {
			o.addProperty("in_world", false);
			return o;
		}
		o.addProperty("in_world", true);
		var server = mc.getSingleplayerServer();
		if (server != null) {
			o.addProperty("name", server.getWorldData().getLevelName());
			o.addProperty("seed", server.overworld().getSeed());
		}
		o.addProperty("game_time", level.getGameTime());
		o.addProperty("day_time", level.getOverworldClockTime());
		o.addProperty("raining", level.isRaining());
		o.addProperty("thundering", level.isThundering());
		o.addProperty("render_distance", mc.options.getEffectiveRenderDistance());
		o.addProperty("loaded_chunks", level.getChunkSource().getLoadedChunksCount());
		o.addProperty("chunks_rendered", mc.levelRenderer.hasRenderedAllSections());
		return o;
	}

	public static JsonObject client() {
		Minecraft mc = Minecraft.getInstance();
		JsonObject o = new JsonObject();
		o.addProperty("minecraft", net.minecraft.SharedConstants.getCurrentVersion().name());
		var info = RenderSystem.getDevice().getDeviceInfo();
		o.addProperty("backend", info.backendName());
		o.addProperty("gpu", info.name());
		o.addProperty("driver", info.driverInfo());
		o.addProperty("window_width", mc.getWindow().getWidth());
		o.addProperty("window_height", mc.getWindow().getHeight());
		o.addProperty("fps", mc.getFps());
		JsonArray mods = new JsonArray();
		for (var m : FabricLoader.getInstance().getAllMods()) {
			String id = m.getMetadata().getId();
			if (id.startsWith("fabric-") || id.equals("java") || id.equals("mixinextras")) continue;
			mods.add(id + " " + m.getMetadata().getVersion().getFriendlyString());
		}
		o.add("mods", mods);
		return o;
	}
}
