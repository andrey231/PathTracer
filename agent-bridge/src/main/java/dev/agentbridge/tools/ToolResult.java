package dev.agentbridge.tools;

import com.google.gson.JsonObject;

public record ToolResult(JsonObject data, byte[] png) {
	public static ToolResult of(JsonObject data) {
		return new ToolResult(data, null);
	}

	public static ToolResult ok() {
		JsonObject o = new JsonObject();
		o.addProperty("ok", true);
		return new ToolResult(o, null);
	}
}
