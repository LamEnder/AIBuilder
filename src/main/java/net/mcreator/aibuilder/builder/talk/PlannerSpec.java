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
 * The "spec" object of the planner/talk reply. With action "build", the model describes WHAT to build in a few fields; it
 * never writes blocks or coordinates:
 * {"kind": "house", "footprint": [9, 7], "floors": 2, "roof": "gable",
 *  "style": {"wall": "spruce_planks", "roof": "dark_oak_stairs", ...}, "features": ["door", "windows"], "modules": [],
 *  "logic": "", "library": ""}
 * {@code talk/BuildRouter} turns it into a build: a named library design, the redstone compiler ("logic"), or the voxel
 * generator. Edits send the current spec plus the instruction back ({@link #EDIT_PROMPT}, {@link #editSchema(boolean)}).
 */
public final class PlannerSpec {
	public static final List<String> KINDS = List.of("house", "cabin", "cottage", "tower", "bridge", "barn", "shop", "church", "temple", "castle",
			"wall", "gate", "well", "pool", "fountain", "windmill", "lighthouse", "shelter", "farm", "garden", "statue", "redstone", "other");
	public static final List<String> ROOFS = List.of("gable", "hip", "flat", "dome", "pyramid", "none");
	public static final List<String> FEATURES = List.of("door", "windows", "chimney", "porch", "balcony", "fence", "garden", "path", "bed", "storage",
			"crafting", "furnace", "lights", "stairs", "basement", "second_floor", "tower", "bell", "water");
	/** Style slots: the material roles of the voxel export (palette "role"). */
	public static final List<String> STYLE_SLOTS = List.of("wall", "roof", "floor", "frame", "glass", "accent");
	/** Where to place a build: in front of the player ("here") or relative to an existing build. */
	public static final List<String> PLACES = List.of("here", "next_to", "in_front", "behind", "left", "right", "north", "south", "east", "west", "on_top");

	/** The spec fields, shared by the talk prompt and the spec-edit prompt. */
	private static final String FIELDS = """
			- kind: house, cabin, cottage, tower, bridge, barn, shop, church, temple, castle, wall, gate, well, pool, fountain, windmill, lighthouse, shelter, farm, garden, statue, redstone or other
			- footprint: [width, depth] in blocks, 3 to 96 each (over 32 on a side is built from several parts, planned later); floors: 1 to 4
			- roof: gable, hip, flat, dome, pyramid or none (use none for open builds like pool, fountain, bridge)
			- style: Minecraft block ids (without "minecraft:") for the slots wall, roof, floor, frame, glass, accent; leave out slots you don't care about
			- features: any of door, windows, chimney, porch, balcony, fence, garden, path, bed, storage, crafting, furnace, lights, stairs, basement, second_floor, tower, bell, water
			- modules: names of redstone modules for redstone requests (e.g. "piston_door_2x2", "t_flip_flop", "clock", "pulse_extender"), otherwise []
			- logic: for a redstone circuit of levers and lamps, the lamp outputs as boolean expressions of the lever inputs, e.g. "light = a and not b" or "x = a xor b; y = a and b" (at most 4 inputs and 4 outputs; and, or, not, xor, parentheses); otherwise ""
			- library: the exact name of one of Jen's saved designs if the player asks for it by name, otherwise ""
			- place: where to build — "here" (in front of the player, default), or "next_to", "in_front", "behind", "left", "right", "north", "south", "east", "west", "on_top" (relative to the last build when adding a new part or placing beside an existing build)
			""";

	private PlannerSpec() {
	}

	/** Added to the talk prompt: how to fill in "spec" for action "build", plus the names of the saved designs. */
	public static String promptSection() {
		List<String> designs = net.mcreator.aibuilder.builder.library.BlueprintLibrary.names(40);
		return """

				When action is "build", also add a "spec" object that describes the build in a few fields (no blocks, no coordinates):
				"spec": {"kind": "house", "footprint": [9, 7], "floors": 1, "roof": "gable", "style": {"wall": "spruce_planks", "roof": "spruce_stairs", "floor": "oak_planks", "frame": "spruce_log", "glass": "glass_pane", "accent": "cobblestone"}, "features": ["door", "windows", "lights"], "modules": [], "logic": "", "library": "", "place": "here"}
				""" + FIELDS + """
				Use what the player said; pick sensible defaults for the rest. Keep "prompt" as a one-line description too. For every other action leave "spec" out.
				""" + (designs.isEmpty() ? "Jen has no saved designs yet.\n" : "Jen's saved designs: " + String.join(", ", designs) + "\n");
	}

	/** System prompt of the spec-edit call: current spec + the player's change -> the complete new spec. */
	public static final String EDIT_PROMPT = """
			You are Jen, a Minecraft builder. The player wants to change the build you just made. You get its current spec (a short
			description of the build, not blocks) and the change. Answer with JSON: {"reply": "<one short sentence to the player>", "spec": <the COMPLETE new spec>}.
			Change only what the player asked for and copy every other field exactly. Spec fields:
			""" + FIELDS + """
			If the spec has a "layout" (a big build made of parts), keep it and change only the parts the player means, using the part
			ids already in it (e.g. "make the north east tower taller" -> parts: [{"id": "tower_ne", "floors": 4}]).
			""" + net.mcreator.aibuilder.builder.gen.Layout.TEXT;

	/** Schema of the spec-edit answer: {"reply": string, "spec": spec}; with {@code layout} the spec must carry its layout too. */
	public static JsonObject editSchema(boolean layout) {
		JsonObject props = new JsonObject();
		props.add("reply", type("string"));
		JsonObject spec = schema();
		if (layout) {
			spec.getAsJsonObject("properties").add("layout", net.mcreator.aibuilder.builder.gen.Layout.schema());
			spec.getAsJsonArray("required").add("layout");
		}
		props.add("spec", spec);
		JsonObject o = type("object");
		o.add("properties", props);
		JsonArray req = new JsonArray();
		req.add("reply");
		req.add("spec");
		o.add("required", req);
		o.addProperty("additionalProperties", false);
		return o;
	}

	/** JSON schema of the spec object. */
	public static JsonObject schema() {
		JsonObject props = new JsonObject();
		props.add("kind", enumOf(KINDS));
		JsonObject size = new JsonObject();
		size.addProperty("type", "integer");
		size.addProperty("minimum", 3);
		size.addProperty("maximum", 96);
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
		props.add("logic", type("string"));
		props.add("library", type("string"));
		props.add("place", enumOf(PLACES));
		JsonObject o = type("object");
		o.add("properties", props);
		JsonArray req = new JsonArray();
		for (String r : List.of("kind", "footprint", "floors", "roof", "style", "features", "modules", "logic", "library", "place"))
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

	/** One-line build description from a spec (generator conditioning text when the planner gave no "prompt"). */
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

	static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim() : "";
	}

	/**
	 * Writes the exact system prompt and reply schema Jen uses for talk with the spec on, for the offline planner eval
	 * (misc/eval/). Args: output folder. Reads config/aibuilder/talk_prompt.md through AIBuilderConfig (read only).
	 */
	public static void writeEvalFiles(Path out) throws IOException {
		Files.createDirectories(out);
		Files.writeString(out.resolve("talk_system.md"), TalkManager.systemPrompt(), StandardCharsets.UTF_8);
		Files.writeString(out.resolve("talk_schema.json"), new GsonBuilder().setPrettyPrinting().create().toJson(TalkManager.replySchema()),
				StandardCharsets.UTF_8);
	}

	public static @Nullable JsonObject specOf(@Nullable JsonObject reply) {
		return reply != null && reply.has("spec") && reply.get("spec").isJsonObject() ? reply.getAsJsonObject("spec") : null;
	}
}
