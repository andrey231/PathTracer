package dev.agentbridge.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentbridge.AgentBridge;
import dev.agentbridge.tools.Args;
import dev.agentbridge.tools.Tool;
import dev.agentbridge.tools.ToolRegistry;
import dev.agentbridge.tools.ToolResult;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class BridgeServer {
	public static final String MCP_PROTOCOL = "2025-06-18";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	private static final Gson COMPACT = new GsonBuilder().disableHtmlEscaping().create();

	private final HttpServer http;
	private final ExecutorService pool;
	private final String token;
	private final String version;

	private BridgeServer(HttpServer http, ExecutorService pool, String token, String version) {
		this.http = http;
		this.pool = pool;
		this.token = token;
		this.version = version;
	}

	public static BridgeServer start(int port, String token, String version) throws IOException {
		InetAddress loopback = InetAddress.getLoopbackAddress();
		HttpServer http = null;
		IOException last = null;
		for (int p = port; p < port + 10; p++) {
			try {
				http = HttpServer.create(new InetSocketAddress(loopback, p), 16);
				break;
			} catch (IOException e) {
				last = e;
			}
		}
		if (http == null) throw last;
		ExecutorService pool = Executors.newCachedThreadPool(r -> {
			Thread t = new Thread(r, "agentbridge-http");
			t.setDaemon(true);
			return t;
		});
		BridgeServer server = new BridgeServer(http, pool, token, version);
		http.setExecutor(pool);
		http.createContext("/", server::handle);
		http.start();
		return server;
	}

	public int port() {
		return http.getAddress().getPort();
	}

	public void stop() {
		http.stop(0);
		pool.shutdownNow();
	}

	private void handle(HttpExchange ex) throws IOException {
		try (ex) {
			String path = ex.getRequestURI().getPath();
			if (!originAllowed(ex)) {
				send(ex, 403, error("forbidden origin"));
				return;
			}
			if (path.equals("/health")) {
				JsonObject o = new JsonObject();
				o.addProperty("ok", true);
				o.addProperty("name", "agent-bridge");
				o.addProperty("version", version);
				send(ex, 200, o);
				return;
			}
			if (!authorized(ex)) {
				send(ex, 401, error("missing or wrong token (Authorization: Bearer <token>)"));
				return;
			}
			if (path.equals("/mcp")) {
				if (!ex.getRequestMethod().equals("POST")) {
					ex.getResponseHeaders().add("Allow", "POST");
					ex.sendResponseHeaders(405, -1);
					return;
				}
				handleMcp(ex);
				return;
			}
			if (path.equals("/api/tools") || path.equals("/api") || path.equals("/api/")) {
				JsonObject o = new JsonObject();
				o.add("tools", toolList());
				send(ex, 200, o);
				return;
			}
			if (path.startsWith("/api/")) {
				handleApi(ex, path.substring(5));
				return;
			}
			send(ex, 404, error("unknown path " + path));
		} catch (Throwable t) {
			AgentBridge.LOGGER.error("[agentbridge] request failed", t);
		}
	}

	private boolean authorized(HttpExchange ex) {
		if (token == null) return true;
		String auth = ex.getRequestHeaders().getFirst("Authorization");
		if (auth != null && auth.equals("Bearer " + token)) return true;
		String alt = ex.getRequestHeaders().getFirst("X-Agent-Token");
		return token.equals(alt);
	}

	private static boolean originAllowed(HttpExchange ex) {
		String origin = ex.getRequestHeaders().getFirst("Origin");
		if (origin == null || origin.equals("null")) return true;
		try {
			String host = URI.create(origin).getHost();
			return host != null && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]"));
		} catch (Exception e) {
			return false;
		}
	}

	private void handleApi(HttpExchange ex, String name) throws IOException {
		Tool tool = ToolRegistry.get(name);
		if (tool == null) {
			send(ex, 404, error("unknown tool '" + name + "'"));
			return;
		}
		JsonObject args;
		try {
			args = parseBody(ex);
		} catch (Exception e) {
			send(ex, 400, error("body must be a JSON object: " + e.getMessage()));
			return;
		}
		String query = ex.getRequestURI().getQuery();
		boolean raw = query != null && query.contains("raw=1");
		boolean inline = query != null && query.contains("inline=1");
		try {
			ToolResult r = invoke(tool, args);
			if (raw && r.png() != null) {
				ex.getResponseHeaders().add("Content-Type", "image/png");
				ex.sendResponseHeaders(200, r.png().length);
				try (OutputStream os = ex.getResponseBody()) {
					os.write(r.png());
				}
				return;
			}
			JsonObject o = new JsonObject();
			o.addProperty("ok", true);
			JsonObject data = r.data().deepCopy();
			if (inline && r.png() != null) data.addProperty("image_base64", Base64.getEncoder().encodeToString(r.png()));
			o.add("result", data);
			send(ex, 200, o);
		} catch (Exception e) {
			send(ex, e instanceof Args.BadArgument ? 400 : 500, error(message(e)));
		}
	}

	private ToolResult invoke(Tool tool, JsonObject args) throws Exception {
		try {
			return tool.handler().invoke(new Args(args)).get(tool.timeoutMs(), TimeUnit.MILLISECONDS);
		} catch (ExecutionException | CompletionException e) {
			Throwable c = e.getCause() != null ? e.getCause() : e;
			if (c instanceof Exception ce) throw ce;
			throw new RuntimeException(c);
		} catch (TimeoutException e) {
			throw new TimeoutException("tool '" + tool.name() + "' did not finish within " + tool.timeoutMs() + " ms");
		}
	}

	private static String message(Throwable e) {
		String m = e.getMessage();
		return e.getClass().getSimpleName() + (m == null ? "" : ": " + m);
	}

	private void handleMcp(HttpExchange ex) throws IOException {
		JsonElement body;
		try {
			body = JsonParser.parseString(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
		} catch (Exception e) {
			send(ex, 400, rpcError(null, -32700, "parse error"));
			return;
		}
		if (body.isJsonArray()) {
			JsonArray out = new JsonArray();
			for (JsonElement el : body.getAsJsonArray()) {
				JsonObject r = rpc(el.getAsJsonObject());
				if (r != null) out.add(r);
			}
			if (out.isEmpty()) ex.sendResponseHeaders(202, -1);
			else send(ex, 200, out);
			return;
		}
		JsonObject r = rpc(body.getAsJsonObject());
		if (r == null) ex.sendResponseHeaders(202, -1);
		else send(ex, 200, r);
	}

	private JsonObject rpc(JsonObject req) {
		JsonElement id = req.get("id");
		String method = req.has("method") ? req.get("method").getAsString() : "";
		JsonObject params = req.has("params") && req.get("params").isJsonObject() ? req.getAsJsonObject("params") : new JsonObject();
		if (id == null || id.isJsonNull()) return null;
		try {
			JsonObject result = switch (method) {
				case "initialize" -> {
					JsonObject r = new JsonObject();
					r.addProperty("protocolVersion", params.has("protocolVersion") ? params.get("protocolVersion").getAsString() : MCP_PROTOCOL);
					JsonObject caps = new JsonObject();
					JsonObject tools = new JsonObject();
					tools.addProperty("listChanged", false);
					caps.add("tools", tools);
					r.add("capabilities", caps);
					JsonObject info = new JsonObject();
					info.addProperty("name", "agent-bridge");
					info.addProperty("version", version);
					r.add("serverInfo", info);
					r.addProperty("instructions", INSTRUCTIONS);
					yield r;
				}
				case "ping" -> new JsonObject();
				case "tools/list" -> {
					JsonObject r = new JsonObject();
					r.add("tools", toolList());
					yield r;
				}
				case "tools/call" -> callTool(params);
				default -> null;
			};
			if (result == null) return rpcError(id, -32601, "method not found: " + method);
			JsonObject resp = new JsonObject();
			resp.addProperty("jsonrpc", "2.0");
			resp.add("id", id);
			resp.add("result", result);
			return resp;
		} catch (Exception e) {
			return rpcError(id, -32603, message(e));
		}
	}

	private JsonObject callTool(JsonObject params) {
		String name = params.has("name") ? params.get("name").getAsString() : "";
		JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject() ? params.getAsJsonObject("arguments") : new JsonObject();
		JsonObject result = new JsonObject();
		JsonArray content = new JsonArray();
		Tool tool = ToolRegistry.get(name);
		if (tool == null) {
			content.add(text("unknown tool '" + name + "'"));
			result.addProperty("isError", true);
		} else {
			try {
				ToolResult r = invoke(tool, args);
				content.add(text(GSON.toJson(r.data())));
				if (r.png() != null) {
					JsonObject img = new JsonObject();
					img.addProperty("type", "image");
					img.addProperty("data", Base64.getEncoder().encodeToString(r.png()));
					img.addProperty("mimeType", "image/png");
					content.add(img);
				}
				result.addProperty("isError", false);
			} catch (Exception e) {
				content.add(text(message(e)));
				result.addProperty("isError", true);
			}
		}
		result.add("content", content);
		return result;
	}

	private static JsonObject text(String s) {
		JsonObject o = new JsonObject();
		o.addProperty("type", "text");
		o.addProperty("text", s);
		return o;
	}

	private static JsonObject rpcError(JsonElement id, int code, String msg) {
		JsonObject resp = new JsonObject();
		resp.addProperty("jsonrpc", "2.0");
		resp.add("id", id);
		JsonObject err = new JsonObject();
		err.addProperty("code", code);
		err.addProperty("message", msg);
		resp.add("error", err);
		return resp;
	}

	private static final String INSTRUCTIONS = """
			Agent Bridge drives a running Minecraft client for testing. Typical flow: get_state -> \
			create_world or load_world -> wait_until(world_ready) -> set_camera / run_command -> \
			wait_frames -> screenshot. Use get_errors after each step to catch exceptions and Vulkan \
			validation errors. Coordinates are world block coordinates; yaw 0 = south (+Z), 90 = west, \
			pitch -90 = straight up, 90 = straight down.""";

	private static JsonArray toolList() {
		JsonArray arr = new JsonArray();
		for (Tool t : ToolRegistry.all()) {
			JsonObject o = new JsonObject();
			o.addProperty("name", t.name());
			o.addProperty("description", t.description());
			o.add("inputSchema", t.inputSchema());
			arr.add(o);
		}
		return arr;
	}

	private static JsonObject parseBody(HttpExchange ex) throws IOException {
		String s = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
		if (s.isEmpty()) return new JsonObject();
		return JsonParser.parseString(s).getAsJsonObject();
	}

	private static JsonObject error(String msg) {
		JsonObject o = new JsonObject();
		o.addProperty("ok", false);
		o.addProperty("error", msg);
		return o;
	}

	private static void send(HttpExchange ex, int status, JsonElement body) throws IOException {
		byte[] bytes = COMPACT.toJson(body).getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
		ex.sendResponseHeaders(status, bytes.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(bytes);
		}
	}
}
