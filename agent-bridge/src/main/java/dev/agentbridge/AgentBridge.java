package dev.agentbridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.agentbridge.server.BridgeServer;
import dev.agentbridge.tools.CameraTools;
import dev.agentbridge.tools.CommandTools;
import dev.agentbridge.tools.LogTools;
import dev.agentbridge.tools.OptionTools;
import dev.agentbridge.tools.ScreenshotTools;
import dev.agentbridge.tools.StateTools;
import dev.agentbridge.tools.WaitTools;
import dev.agentbridge.tools.WorldTools;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;

public final class AgentBridge implements ClientModInitializer {
	public static final Logger LOGGER = LoggerFactory.getLogger("agentbridge");
	public static final LogBuffer LOG = new LogBuffer(5000);
	public static final LogBuffer CHAT = new LogBuffer(1000);
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private static BridgeServer server;

	static final class Config {

		Boolean enabled = null;
		int port = 25599;
		boolean requireToken = true;
	}

	public static Path dataDir() {
		return FabricLoader.getInstance().getGameDir().resolve("agent-bridge");
	}

	@Override
	public void onInitializeClient() {
		Config cfg = loadConfig();
		boolean enabled = cfg.enabled != null ? cfg.enabled : FabricLoader.getInstance().isDevelopmentEnvironment();
		if (!enabled) {
			LOGGER.info("[agentbridge] disabled (not a development environment; set \"enabled\": true in config/agentbridge.json)");
			return;
		}

		LogBuffer.installLog4j(LOG);
		ClientReceiveMessageEvents.GAME.register((message, overlay) ->
				CHAT.add(overlay ? "OVERLAY" : "GAME", "", "", message.getString()));
		ClientReceiveMessageEvents.CHAT.register((message, signed, sender, params, time) ->
				CHAT.add("CHAT", sender == null ? "" : sender.name(), "", message.getString()));

		StateTools.register();
		WorldTools.register();
		CameraTools.register();
		CommandTools.register();
		ScreenshotTools.register();
		WaitTools.register();
		LogTools.register();
		OptionTools.register();

		try {
			String token = cfg.requireToken ? persistentToken() : null;
			String version = FabricLoader.getInstance().getModContainer("agentbridge")
					.map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
			server = BridgeServer.start(cfg.port, token, version);
			writeEndpoint(server.port(), token);
			LOGGER.info("[agentbridge] listening on http://127.0.0.1:{} (MCP: /mcp, HTTP: /api/<tool>), token in {}",
					server.port(), dataDir().resolve("endpoint.json"));
			ClientLifecycleEvents.CLIENT_STOPPING.register(client -> server.stop());
		} catch (Exception e) {
			LOGGER.error("[agentbridge] failed to start the server", e);
		}
	}

	private static String persistentToken() throws Exception {
		Path f = dataDir().resolve("token.txt");
		if (Files.isRegularFile(f)) {
			String t = Files.readString(f, StandardCharsets.UTF_8).trim();
			if (t.length() >= 16) return t;
		}
		Files.createDirectories(dataDir());
		String t = HexFormat.of().formatHex(new SecureRandom().generateSeed(16));
		Files.writeString(f, t, StandardCharsets.UTF_8);
		return t;
	}

	private static void writeEndpoint(int port, String token) throws Exception {
		Files.createDirectories(dataDir());
		JsonObject o = new JsonObject();
		o.addProperty("api", "http://127.0.0.1:" + port + "/api/");
		o.addProperty("mcp", "http://127.0.0.1:" + port + "/mcp");
		o.addProperty("port", port);
		if (token != null) o.addProperty("token", token);
		o.addProperty("pid", ProcessHandle.current().pid());
		Files.writeString(dataDir().resolve("endpoint.json"), GSON.toJson(o), StandardCharsets.UTF_8);
	}

	private static Config loadConfig() {
		Path f = FabricLoader.getInstance().getConfigDir().resolve("agentbridge.json");
		try {
			if (Files.isRegularFile(f)) {
				Config c = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Config.class);
				if (c != null) return c;
			} else {
				Files.createDirectories(f.getParent());
				Files.writeString(f, GSON.toJson(new Config()), StandardCharsets.UTF_8);
			}
		} catch (Exception e) {
			LOGGER.warn("[agentbridge] bad config {}, using defaults", f, e);
		}
		return new Config();
	}
}
