package dev.agentbridge.tools;

import com.google.gson.JsonObject;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ToolRegistry {
	private static final Map<String, Tool> TOOLS = new LinkedHashMap<>();

	private ToolRegistry() {}

	public static synchronized void register(Tool tool) {
		if (TOOLS.putIfAbsent(tool.name(), tool) != null) throw new IllegalStateException("duplicate tool " + tool.name());
	}

	public static synchronized void register(String name, String description, JsonObject schema, long timeoutMs, Tool.Handler handler) {
		register(new Tool(name, description, schema, timeoutMs, handler));
	}

	public static synchronized Tool get(String name) {
		return TOOLS.get(name);
	}

	public static synchronized Collection<Tool> all() {
		return java.util.List.copyOf(TOOLS.values());
	}
}
