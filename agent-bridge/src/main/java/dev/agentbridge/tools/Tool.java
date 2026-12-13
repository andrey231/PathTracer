package dev.agentbridge.tools;

import com.google.gson.JsonObject;

import java.util.concurrent.CompletableFuture;

public record Tool(String name, String description, JsonObject inputSchema, long timeoutMs, Handler handler) {
	@FunctionalInterface
	public interface Handler {

		CompletableFuture<ToolResult> invoke(Args args) throws Exception;
	}
}
