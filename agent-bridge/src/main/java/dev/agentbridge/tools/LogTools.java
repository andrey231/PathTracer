package dev.agentbridge.tools;

import dev.agentbridge.AgentBridge;
import dev.agentbridge.LogBuffer;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

public final class LogTools {
	private LogTools() {}

	private static int rank(String level) {
		return switch (level.toUpperCase(Locale.ROOT)) {
			case "TRACE" -> 0;
			case "DEBUG" -> 1;
			case "INFO" -> 2;
			case "WARN" -> 3;
			case "ERROR" -> 4;
			case "FATAL" -> 5;
			default -> 2;
		};
	}

	public static boolean isError(LogBuffer.Entry e) {
		String m = e.message();
		return rank(e.level()) >= 4 || m.contains("Exception") || m.contains("VUID-") || m.contains("Caused by");
	}

	public static boolean isDevNoise(LogBuffer.Entry e) {
		String m = e.message();
		return e.logger().contains("realmsclient")
				|| m.startsWith("Failed to fetch user properties")
				|| m.contains("Failed to parse into SignedJWT")
				|| m.startsWith("Couldn't connect to realms");
	}

	public static void register() {
		ToolRegistry.register("get_log",
				"Game log lines. Pass since = next_since of the previous call to get only new lines; since=0 returns the last "
						+ "'limit' lines. Optional filters: min_level (INFO/WARN/ERROR), contains (substring), logger (substring).",
				Schema.obj()
						.prop("since", "integer", "Sequence number; default 0")
						.prop("limit", "integer", "Max lines (default 100, max 1000)")
						.enumProp("min_level", "Minimum level (default INFO)", "INFO", "WARN", "ERROR")
						.prop("contains", "string", "Only lines containing this text")
						.prop("logger", "string", "Only loggers whose name contains this text")
						.build(),
				5_000,
				args -> {
					int min = rank(args.str("min_level", "INFO"));
					String contains = args.str("contains", null), logger = args.str("logger", null);
					var r = AgentBridge.LOG.query(args.lng("since", 0), clampLimit(args), e -> rank(e.level()) >= min
							&& (contains == null || e.message().contains(contains))
							&& (logger == null || e.logger().contains(logger)));
					return CompletableFuture.completedFuture(ToolResult.of(r));
				});

		ToolRegistry.register("get_errors",
				"Errors since a sequence number: ERROR/FATAL log lines, exceptions and Vulkan validation messages (VUID-...). "
						+ "Call with since = next_since from the previous call to see only new problems. Known offline-dev-client "
						+ "noise (Realms, account services) is skipped unless include_noise=true.",
				Schema.obj()
						.prop("since", "integer", "Sequence number; default 0")
						.prop("limit", "integer", "Max entries (default 50, max 1000)")
						.prop("include_noise", "boolean", "Also return known harmless dev-client errors (default false)")
						.build(),
				5_000,
				args -> {
					boolean noise = args.bool("include_noise", false);
					return CompletableFuture.completedFuture(ToolResult.of(AgentBridge.LOG.query(args.lng("since", 0),
							Math.min(1000, Math.max(1, args.integer("limit", 50))), e -> isError(e) && (noise || !isDevNoise(e)))));
				});

		ToolRegistry.register("get_chat",
				"Chat and system messages shown to the player (including messages from mods). Use since like get_log.",
				Schema.obj()
						.prop("since", "integer", "Sequence number; default 0")
						.prop("limit", "integer", "Max messages (default 100)")
						.build(),
				5_000,
				args -> CompletableFuture.completedFuture(ToolResult.of(AgentBridge.CHAT.query(args.lng("since", 0), clampLimit(args), e -> true))));
	}

	private static int clampLimit(Args args) {
		return Math.min(1000, Math.max(1, args.integer("limit", 100)));
	}
}
