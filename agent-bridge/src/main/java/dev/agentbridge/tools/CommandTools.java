package dev.agentbridge.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agentbridge.AgentBridge;
import dev.agentbridge.FrameScheduler;
import net.minecraft.client.Minecraft;

public final class CommandTools {
	private CommandTools() {}

	public static void register() {
		ToolRegistry.register("run_command",
				"Run a chat command as the player (e.g. 'time set night', 'weather clear', 'setblock 0 64 0 torch', "
						+ "'gamerule advance_time false'). The leading slash is optional. Returns the chat/system messages that "
						+ "arrived in response (waits up to wait_ms, default 500).",
				Schema.obj()
						.prop("command", "string", "Command without or with leading '/'")
						.prop("wait_ms", "integer", "How long to collect response messages (default 500, max 10000)")
						.required("command").build(),
				20_000,
				args -> {
					String cmd = args.requireStr("command").trim();
					if (cmd.startsWith("/")) cmd = cmd.substring(1);
					long waitMs = Math.max(0, Math.min(10_000, args.lng("wait_ms", 500)));
					final String command = cmd;
					long before = AgentBridge.CHAT.lastSeq();
					long start = System.nanoTime();
					return FrameScheduler.call(() -> {
						var conn = Minecraft.getInstance().getConnection();
						if (conn == null) throw new IllegalStateException("not in a world");
						conn.sendCommand(command);
						return null;
					}).thenCompose(v -> FrameScheduler.waitUntil(
							() -> System.nanoTime() - start > waitMs * 1_000_000L, waitMs + 5_000, "command response"))
							.thenApply(v -> {
								JsonObject r = AgentBridge.CHAT.query(before, 100, e -> true);
								JsonArray msgs = new JsonArray();
								for (var el : r.getAsJsonArray("entries")) msgs.add(el.getAsJsonObject().get("message"));
								JsonObject o = new JsonObject();
								o.addProperty("command", command);
								o.add("messages", msgs);
								return ToolResult.of(o);
							});
				});
	}
}
