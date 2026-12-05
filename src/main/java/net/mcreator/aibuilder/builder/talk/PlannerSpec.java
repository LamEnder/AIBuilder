package net.mcreator.aibuilder.builder.talk;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Roadmap Phase D: the optional "spec" object in talk replies. With action "build", a small model describes WHAT to
 * build in a few fields instead of writing blocks:
 * {"kind": "house", "footprint": [9, 7], "floors": 2, "roof": "gable",
 *  "style": {"wall": "spruce_planks", "roof": "dark_oak_stairs", ...}, "features": ["door", "windows"], "modules": []}
 * The voxel generator (Phase C) will turn it into geometry. Until then the build still goes through the old path
 * (the "prompt" text, or {@link #describe} of the spec when the prompt is empty). Switched on by config talkSpec.
 */
public final class PlannerSpec {
	public static final List<String> KINDS = List.of("house", "cabin", "cottage", "tower", "bridge", "barn", "shop", "church", "temple", "castle",
			"wall", "gate", "well", "windmill", "lighthouse", "shelter", "farm", "garden", "statue", "redstone", "other");
	public static final List<String> ROOFS = List.of("gable", "hip", "flat", "dome", "pyramid", "none");
	public static final List<String> FEATURES = List.of("door", "windows", "chimney", "porch", "balcony", "fence", "garden", "path", "bed", "storage",
			"crafting", "furnace", "lights", "stairs", "basement", "second_floor", "tower", "bell", "water");
	/** Style slots: the material roles of the voxel export (palette "role"). */
	public static final List<String> STYLE_SLOTS = List.of("wall", "roof", "floor", "frame", "glass", "accent");

	public static final String PROMPT_SECTION = """

			When action is "build", also add a "spec" object that describes the build in a few fields (no blocks):
			"spec": {"kind": "house", "footprint": [9, 7], "floors": 1, "roof": "gable", "style": {"wall": "spruce_planks", "roof": "spruce_stairs", "floor": "oak_planks", "frame": "spruce_log", "glass": "glass_pane", "accent": "cobblestone"}, "features": ["door", "windows", "lights"], "modules": []}
			- kind: house, cabin, cottage, tower, bridge, barn, shop, church, temple, castle, wall, gate, well, windmill, lighthouse, shelter, farm, garden, statue, redstone or other
			- footprint: [width, depth] in blocks, 3 to 32 each; floors: 1 to 4
			- roof: gable, hip, flat, dome, pyramid or none
			- style: Minecraft block ids (without "minecraft:") for the slots wall, roof, floor, frame, glass, accent; leave out slots you don't care about
			- features: any of door, windows, chimney, porch, balcony, fence, garden, path, bed, storage, crafting, furnace, lights, stairs, basement, second_floor, tower, bell, water
			- modules: names of redstone modules for redstone requests (e.g. "piston_door_2x2", "t_flip_flop", "clock", "pulse_extender"), otherwise []
			Use what the player said; pick sensible defaults for the rest. Keep "prompt" as a one-line description too. For every other action leave "spec" out.
			""";

	private PlannerSpec() {
	}

	/** JSON schema of the spec object. */
	public static JsonObject schema() {
		JsonObject props = new JsonObject();
		props.add("kind", enumOf(KINDS));
		JsonObject size = new JsonObject();
		size.addProperty("type", "integer");
		size.addProperty("minimum", 3);
		size.addProperty("maximum", 32);
		JsonObject footprint = new JsonObject();
		footprint.addProperty("type", "array");
		footprint.add("items", size);
		footprint.addProperty("minItems", 2);
		footprint.addProperty("maxItems", 2);
		props.add("footprint", footprint);
		JsonObject floors = new JsonObject();
		floors.addProperty("type", "integer");
		floors.addProperty("minimum", 1);
		floors.addProperty("maximum", 4);
		props.add("floors", floors);
		props.add("roof", enumOf(ROOFS));
		JsonObject styleProps = new JsonObject();
		for (String s : STYLE_SLOTS)
			styleProps.add(s, type("string"));
		JsonObject style = type("object");
		style.add("properties", styleProps);
		style.addProperty("additionalProperties", false);
		props.add("style", style);
		JsonObject features = type("array");
		features.add("items", enumOf(FEATURES));
		props.add("features", features);
		JsonObject modules = type("array");
		modules.add("items", type("string"));
		props.add("modules", modules);
		JsonObject o = type("object");
		o.add("properties", props);
		JsonArray req = new JsonArray();
		for (String r : List.of("kind", "footprint", "floors", "roof", "style", "features", "modules"))
			req.add(r);
		o.add("required", req);
		o.addProperty("additionalProperties", false);
		return o;
	}

	private static JsonObject type(String t) {
		JsonObject o = new JsonObject();
		o.addProperty("type", t);
		return o;
	}

	private static JsonObject enumOf(List<String> values) {
		JsonObject o = type("string");
		JsonArray a = new JsonArray();
		values.forEach(a::add);
		o.add("enum", a);
		return o;
	}

	/** One-line build description from a spec, for the old (LLM-writes-blocks) build path. */
	public static String describe(JsonObject spec) {
		StringBuilder sb = new StringBuilder("a");
		String roof = str(spec, "roof");
		int floors = spec.has("floors") && spec.get("floors").isJsonPrimitive() ? spec.get("floors").getAsInt() : 0;
		if (floors > 1)
			sb.append(" ").append(floors).append("-floor");
		sb.append(" ").append(str(spec, "kind").isEmpty() ? "building" : str(spec, "kind"));
		if (spec.has("footprint") && spec.get("footprint").isJsonArray() && spec.getAsJsonArray("footprint").size() == 2)
			sb.append(", ").append(spec.getAsJsonArray("footprint").get(0).getAsInt()).append("x").append(spec.getAsJsonArray("footprint").get(1).getAsInt())
					.append(" footprint");
		if (!roof.isEmpty() && !roof.equals("none"))
			sb.append(", ").append(roof).append(" roof");
		if (spec.has("style") && spec.get("style").isJsonObject()) {
			List<String> s = new ArrayList<>();
			for (Map.Entry<String, JsonElement> e : spec.getAsJsonObject("style").entrySet())
				if (e.getValue().isJsonPrimitive())
					s.add(e.getKey() + " " + e.getValue().getAsString());
			if (!s.isEmpty())
				sb.append(", made of ").append(String.join(", ", s));
		}
		for (String k : List.of("features", "modules"))
			if (spec.has(k) && spec.get(k).isJsonArray() && !spec.getAsJsonArray(k).isEmpty()) {
				List<String> f = new ArrayList<>();
				spec.getAsJsonArray(k).forEach(e -> f.add(e.getAsString().replace('_', ' ')));
				sb.append(k.equals("features") ? ", with " : ", using modules ").append(String.join(", ", f));
			}
		return sb.toString();
	}

	private static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim() : "";
	}

	/**
	 * Writes the exact system prompt and reply schema Jen uses for talk with the spec on, for the offline planner eval
	 * (misc/eval/). Args: output folder. Reads config/aibuilder/talk_prompt.md through AIBuilderConfig (read only).
	 */
	public static void writeEvalFiles(Path out) throws IOException {
		Files.createDirectories(out);
		Files.writeString(out.resolve("talk_system.md"), TalkManager.systemPrompt(true), StandardCharsets.UTF_8);
		Files.writeString(out.resolve("talk_schema.json"), new GsonBuilder().setPrettyPrinting().create().toJson(TalkManager.replySchema(true)),
				StandardCharsets.UTF_8);
	}

	public static @Nullable JsonObject specOf(@Nullable JsonObject reply) {
		return reply != null && reply.has("spec") && reply.get("spec").isJsonObject() ? reply.getAsJsonObject("spec") : null;
	}
}
