package dev.agentbridge.tools;

import com.google.gson.JsonObject;
import dev.agentbridge.FrameScheduler;
import net.minecraft.client.Minecraft;

import java.util.function.BooleanSupplier;

public final class WaitTools {
	private WaitTools() {}

	public static void register() {
		ToolRegistry.register("wait_frames",
				"Wait until N more frames have been rendered (default 1). Use after changes before taking a screenshot.",
				Schema.obj().prop("frames", "integer", "Number of frames, 1..10000").build(), 600_000,
				args -> {
					int n = Math.max(1, Math.min(10_000, args.integer("frames", 1)));
					long start = System.nanoTime();
					return FrameScheduler.waitFrames(n).thenApply(v -> waited(start));
				});

		ToolRegistry.register("wait_until",
				"Wait (without blocking the game) until a condition holds. Conditions: in_game, world_ready (in a world, no loading "
						+ "screen, player chunk loaded), chunks_rendered (vanilla finished compiling visible sections), title, "
						+ "screen:<name> (as in get_state.screen), not_screen:<name>. Fails with a timeout error otherwise.",
				Schema.obj()
						.prop("condition", "string", "Condition, e.g. world_ready or screen:pause")
						.prop("timeout_ms", "integer", "Timeout in milliseconds (default 60000, max 600000)")
						.required("condition").build(),
				610_000,
				args -> {
					String cond = args.requireStr("condition");
					long timeout = Math.max(1, Math.min(600_000, args.lng("timeout_ms", 60_000)));
					BooleanSupplier p = condition(cond);
					long start = System.nanoTime();
					return FrameScheduler.waitUntil(p, timeout, cond).thenApply(v -> waited(start));
				});
	}

	public static BooleanSupplier condition(String cond) {
		return switch (cond) {
			case "in_game" -> () -> StateTools.screenName().equals("in_game");
			case "world_ready" -> StateTools::worldReady;
			case "chunks_rendered" -> () -> StateTools.worldReady() && Minecraft.getInstance().levelRenderer.hasRenderedAllSections();
			case "title" -> () -> StateTools.screenName().equals("title");
			default -> {
				if (cond.startsWith("screen:")) {
					String s = cond.substring(7);
					yield () -> StateTools.screenName().equals(s);
				}
				if (cond.startsWith("not_screen:")) {
					String s = cond.substring(11);
					yield () -> !StateTools.screenName().equals(s);
				}
				throw new Args.BadArgument("unknown condition '" + cond + "'");
			}
		};
	}

	private static ToolResult waited(long startNanos) {
		JsonObject o = new JsonObject();
		o.addProperty("ok", true);
		o.addProperty("waited_ms", (System.nanoTime() - startNanos) / 1_000_000);
		o.addProperty("frame", FrameScheduler.frame());
		return ToolResult.of(o);
	}
}
