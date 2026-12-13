package dev.pathtracer.mc.pack;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ShaderPack {
	public static final int API_VERSION = 1;
	public static final String[] ENTRY_POINTS = {"material", "brdf", "sky", "lights", "tonemap"};

	@FunctionalInterface
	public interface Source {

		String read(String path) throws IOException;
	}

	public final String id;
	public final String name;
	public final String description;
	public final int apiVersion;
	public final Map<String, String> entryPoints = new LinkedHashMap<>();
	public final Map<String, Option> options = new LinkedHashMap<>();
	public final String optionsFile;

	private static final Pattern CODE_OPTION = Pattern.compile(
			"^#\\s*define\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+(\\S+)\\s*//\\s*\\[([^\\]]+)\\]\\s*(.*)$");

	public record Option(String id, String type, String fallback, Double min, Double max,
						 String label, String group, String description, List<String> choices) {
		public boolean slider() {
			return choices.isEmpty() && min != null && max != null && min < max && Double.isFinite(max - min);
		}

		public String normalize(String value) {
			String token = normalizeToken(value);
			return token != null && !choices.isEmpty() && !choices.contains(token) ? null : token;
		}

		private String normalizeToken(String value) {
			if (value == null) return null;
			value = value.trim();
			if (type.equals("bool")) {
				return switch (value) {
					case "true", "1" -> "1";
					case "false", "0" -> "0";
					default -> null;
				};
			}
			try {
				double number = type.equals("int") ? Integer.parseInt(value) : (double) Float.parseFloat(value);
				double lower = min == null ? Double.NEGATIVE_INFINITY : type.equals("int") ? min : min.floatValue();
				double upper = max == null ? Double.POSITIVE_INFINITY : type.equals("int") ? max : max.floatValue();
				return Double.isFinite(number) && number >= lower && number <= upper ? numberToken(number) : null;
			} catch (NumberFormatException e) {
				return null;
			}
		}

		public String numberToken(double number) {
			return type.equals("int") ? Integer.toString((int) Math.round(number)) : Float.toString((float) number);
		}
	}

	private final Source source;

	private ShaderPack(String id, Source source) throws IOException {
		this.id = id;
		this.source = source;
		String manifest = source.read("pack.json");
		if (manifest == null) throw new IOException("pack.json not found");
		JsonObject json = JsonParser.parseString(manifest).getAsJsonObject();
		this.name = json.has("name") ? json.get("name").getAsString() : id;
		this.description = json.has("description") ? json.get("description").getAsString() : "";
		this.apiVersion = json.has("api_version") ? json.get("api_version").getAsInt() : -1;
		if (apiVersion != API_VERSION) {
			throw new IOException("unsupported api_version " + apiVersion + " (this mod supports " + API_VERSION + ")");
		}
		JsonObject entries = json.getAsJsonObject("entry_points");
		if (entries != null) for (var e : entries.entrySet()) entryPoints.put(e.getKey(), e.getValue().getAsString());
		if (json.has("options")) {
			for (JsonElement el : json.getAsJsonArray("options")) {
				JsonObject o = el.getAsJsonObject();
				String optionId = o.get("id").getAsString();
				if (!optionId.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IOException("Invalid option id: " + optionId);
				String type = text(o, "type", "float");
				if (!type.equals("bool") && !type.equals("int") && !type.equals("float")) {
					throw new IOException("Unsupported type for option " + optionId + ": " + type);
				}
				Double min = limit(o, "min", type), max = limit(o, "max", type);
				if (min != null && max != null && min > max) throw new IOException("Invalid range for option " + optionId);
				String label = text(o, "label", optionId);
				String group = text(o, "group", "");
				String description = text(o, "description", "");
				Option option = new Option(optionId, type, null, min, max, label, group, description, List.of());
				String fallback = option.normalize(o.get("default").getAsString());
				if (fallback == null) throw new IOException("Invalid default for option " + optionId);
				options.put(optionId, new Option(optionId, type, fallback, min, max, label, group, description, List.of()));
			}
		}
		optionsFile = text(json, "options_file", "");
		if (!optionsFile.isBlank()) readCodeOptions();
	}

	private void readCodeOptions() throws IOException {
		String code = source.read(optionsFile);
		if (code == null) throw new IOException("Option file not found: " + optionsFile);
		String group = "";
		int lineNumber = 0;
		for (String sourceLine : code.lines().toList()) {
			lineNumber++;
			String line = sourceLine.strip();
			if (line.startsWith("// @group ")) {
				group = line.substring("// @group ".length()).strip();
				continue;
			}
			if (line.isEmpty() || line.startsWith("//")) continue;
			var match = CODE_OPTION.matcher(line);
			if (!match.matches()) throw invalidCodeOption(lineNumber, "expected #define NAME value // [values]");
			String id = match.group(1);
			String initial = match.group(2);
			String spec = match.group(3).strip();
			String[] text = match.group(4).split("\\|", 2);
			String label = text[0].isBlank() ? id : text[0].strip();
			String description = text.length == 2 ? text[1].strip() : "";
			boolean range = spec.contains("..");
			String[] values = range ? spec.split("\\s*\\.\\.\\s*", -1) : spec.split("\\s+");
			if (range && values.length != 2) throw invalidCodeOption(lineNumber, "expected [min..max]");
			boolean bool = initial.equals("true") || initial.equals("false");
			boolean integer = initial.matches("[+-]?\\d+");
			for (String value : values) integer &= value.matches("[+-]?\\d+");
			String type = bool ? "bool" : integer ? "int" : "float";
			Option declaration = new Option(id, type, null, null, null, label, group, description, List.of());
			List<String> tokens = new ArrayList<>();
			for (String value : values) {
				String token = declaration.normalize(value);
				if (token == null) throw invalidCodeOption(lineNumber, "invalid value " + value);
				if (!tokens.contains(token)) tokens.add(token);
			}
			if (tokens.size() < 2) throw invalidCodeOption(lineNumber, "expected at least two distinct values");
			String fallback = declaration.normalize(initial);
			Double min = range ? Double.valueOf(tokens.getFirst()) : null;
			Double max = range ? Double.valueOf(tokens.getLast()) : null;
			if (range && (bool || min >= max)) throw invalidCodeOption(lineNumber, "invalid numeric range");
			var option = new Option(id, type, fallback, min, max, label, group, description, range ? List.of() : List.copyOf(tokens));
			if (option.normalize(fallback) == null) throw invalidCodeOption(lineNumber, "default is outside the allowed values");
			if (options.putIfAbsent(id, option) != null) throw invalidCodeOption(lineNumber, "duplicate option " + id);
		}
	}

	private IOException invalidCodeOption(int line, String message) {
		return new IOException(optionsFile + ":" + line + ": " + message);

	}

	private static String text(JsonObject object, String key, String fallback) {
		return object.has(key) ? object.get(key).getAsString() : fallback;
	}

	private static Double limit(JsonObject object, String key, String type) throws IOException {
		if (!object.has(key)) return null;
		double value = object.get(key).getAsDouble();
		boolean allowed = type.equals("int")
				? value == Math.rint(value) && value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE
				: Float.isFinite((float) value);
		if (!allowed) throw new IOException("Invalid " + key + " for option " + object.get("id").getAsString());
		return value;
	}

	public String read(String path) throws IOException {
		return source.read(path);
	}

	public static ShaderPack builtin() throws IOException {
		String root = "/assets/pathtracer/shaderpacks/default/";
		return new ShaderPack("builtin", path -> classpath(root + path));
	}

	public static ShaderPack fromPath(Path path) throws IOException {
		String id = path.getFileName().toString();
		if (Files.isDirectory(path)) {
			return new ShaderPack(id, p -> {
				Path f = path.resolve(p).normalize();
				if (!f.startsWith(path) || !Files.isRegularFile(f)) return null;
				return Files.readString(f, StandardCharsets.UTF_8);
			});
		}
		String prefix;
		try (ZipFile zip = new ZipFile(path.toFile())) {
			prefix = zipRoot(zip);
		}
		return new ShaderPack(id, file -> {
			try (ZipFile zip = new ZipFile(path.toFile())) {
				ZipEntry entry = zip.getEntry(prefix + file);
				if (entry == null || entry.isDirectory()) return null;
				try (InputStream in = zip.getInputStream(entry)) {
					return new String(in.readAllBytes(), StandardCharsets.UTF_8);
				}
			}
		});
	}

	public static byte[] readIcon(Path path) throws IOException {
		final int maxBytes = 1 << 20;
		if (Files.isDirectory(path)) {
			Path icon = path.resolve("pack.png");
			if (!Files.isRegularFile(icon)) return null;
			try (InputStream in = Files.newInputStream(icon)) {
				byte[] bytes = in.readNBytes(maxBytes + 1);
				return bytes.length <= maxBytes ? bytes : null;
			}
		}
		try (ZipFile zip = new ZipFile(path.toFile())) {
			ZipEntry icon = zip.getEntry(zipRoot(zip) + "pack.png");
			if (icon == null || icon.isDirectory()) return null;
			try (InputStream in = zip.getInputStream(icon)) {
				byte[] bytes = in.readNBytes(maxBytes + 1);
				return bytes.length <= maxBytes ? bytes : null;
			}
		}
	}

	private static String zipRoot(ZipFile zip) {
		if (zip.getEntry("pack.json") != null) return "";
		return zip.stream().map(ZipEntry::getName)
				.filter(name -> name.endsWith("/pack.json") && name.indexOf('/') == name.length() - 10)
				.map(name -> name.substring(0, name.length() - 9)).findFirst().orElse("");
	}

	public static String classpath(String path) throws IOException {
		try (InputStream in = ShaderPack.class.getResourceAsStream(path)) {
			return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
