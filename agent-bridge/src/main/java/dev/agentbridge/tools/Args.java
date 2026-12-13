package dev.agentbridge.tools;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

public final class Args {
	public static final class BadArgument extends IllegalArgumentException {
		public BadArgument(String msg) {
			super(msg);
		}
	}

	private final JsonObject json;

	public Args(JsonObject json) {
		this.json = json == null ? new JsonObject() : json;
	}

	public boolean has(String key) {
		return json.has(key) && !json.get(key).isJsonNull();
	}

	private JsonElement get(String key) {
		return has(key) ? json.get(key) : null;
	}

	public String str(String key, String def) {
		JsonElement e = get(key);
		return e == null ? def : e.getAsString();
	}

	public String requireStr(String key) {
		String s = str(key, null);
		if (s == null || s.isEmpty()) throw new BadArgument("missing argument '" + key + "'");
		return s;
	}

	public double num(String key, double def) {
		JsonElement e = get(key);
		try {
			return e == null ? def : e.getAsDouble();
		} catch (Exception ex) {
			throw new BadArgument("argument '" + key + "' must be a number");
		}
	}

	public double requireNum(String key) {
		if (!has(key)) throw new BadArgument("missing argument '" + key + "'");
		return num(key, 0);
	}

	public int integer(String key, int def) {
		return (int) num(key, def);
	}

	public long lng(String key, long def) {
		JsonElement e = get(key);
		try {
			return e == null ? def : e.getAsLong();
		} catch (Exception ex) {
			throw new BadArgument("argument '" + key + "' must be an integer");
		}
	}

	public boolean bool(String key, boolean def) {
		JsonElement e = get(key);
		return e == null ? def : e.getAsBoolean();
	}

	public JsonElement raw(String key) {
		return get(key);
	}
}
