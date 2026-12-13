package dev.agentbridge.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

public final class Schema {
	private final JsonObject props = new JsonObject();
	private final JsonArray required = new JsonArray();

	public static Schema obj() {
		return new Schema();
	}

	public Schema prop(String name, String type, String description) {
		JsonObject p = new JsonObject();
		p.addProperty("type", type);
		p.addProperty("description", description);
		props.add(name, p);
		return this;
	}

	public Schema enumProp(String name, String description, String... values) {
		JsonObject p = new JsonObject();
		p.addProperty("type", "string");
		p.addProperty("description", description);
		JsonArray e = new JsonArray();
		for (String v : values) e.add(v);
		p.add("enum", e);
		props.add(name, p);
		return this;
	}

	public Schema arrayProp(String name, String itemType, String description) {
		JsonObject p = new JsonObject();
		p.addProperty("type", "array");
		JsonObject items = new JsonObject();
		items.addProperty("type", itemType);
		p.add("items", items);
		p.addProperty("description", description);
		props.add(name, p);
		return this;
	}

	public Schema required(String... names) {
		for (String n : names) required.add(n);
		return this;
	}

	public JsonObject build() {
		JsonObject o = new JsonObject();
		o.addProperty("type", "object");
		o.add("properties", props);
		if (!required.isEmpty()) o.add("required", required);
		return o;
	}
}
