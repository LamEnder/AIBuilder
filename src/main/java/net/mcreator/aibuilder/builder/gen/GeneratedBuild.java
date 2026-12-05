package net.mcreator.aibuilder.builder.gen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.mcreator.aibuilder.builder.AIBuilderConfig;

import org.jspecify.annotations.Nullable;

import java.util.*;

/** Builds plan JSON with one "generate" op, from a talk spec or from a prompt and size (used by talk builds and /aibuild generate). */
public final class GeneratedBuild {
	/** Spec features -> the feature words the voxel export puts in the conditioning (see text_tokens in misc/train/voxel/data.py). */
	private static final Map<String, String> FEATURE_WORDS = Map.of("bed", "feature_beds", "door", "feature_doors", "storage", "feature_containers",
			"crafting", "feature_workstations", "furnace", "feature_workstations", "lights", "feature_lights");
	/** Kinds the generator is not meant for: redstone goes to library modules (roadmap Phase E). */
	private static final Set<String> NOT_GENERATED = Set.of("redstone", "farm", "statue");

	private GeneratedBuild() {
	}

	/** True if this spec should go to the generator instead of the plan model. */
	public static boolean suits(@Nullable JsonObject spec) {
		if (spec == null || !AIBuilderConfig.get().useGenerator || !VoxelGenerator.available())
			return false;
		if (NOT_GENERATED.contains(str(spec, "kind")))
			return false;
		return !spec.has("modules") || !spec.get("modules").isJsonArray() || spec.getAsJsonArray("modules").isEmpty();
	}

	/** Words that mean the request needs redstone or a library module, so it goes to the plan model instead. */
	private static final java.util.regex.Pattern REDSTONE_WORDS = java.util.regex.Pattern.compile(
			"\\b(redstone|piston|pistons|lever|button|repeater|comparator|observer|hopper|dispenser|dropper|circuit|contraption|clock|"
					+ "flip ?flop|t ?flip|latch|logic gate|and gate|or gate|xor|tnt|rail|minecart|automatic|auto|farm|elevator|trap|sorter|statue)\\b");
	/** "9x7" (footprint x by z) or "9x8x7" (x, y, z). */
	private static final java.util.regex.Pattern SIZE = java.util.regex.Pattern.compile("\\b(\\d{1,2})\\s*[x×by ]+\\s*(\\d{1,2})(?:\\s*[x×by ]+\\s*(\\d{1,2}))?\\b");

	private static final java.util.regex.Pattern FLOORS = java.util.regex.Pattern.compile("\\b(one|two|three|four|single|double|[1-4])[ -]?(story|storey|stories|floors?|level)\\b");

	/** For a build reply without a spec: true if the generator is installed and the text names no redstone. */
	public static boolean suitsText(String text) {
		if (!AIBuilderConfig.get().useGenerator || !VoxelGenerator.available())
			return false;
		return !REDSTONE_WORDS.matcher(text.toLowerCase(Locale.ROOT)).find();
	}

	/** Plan JSON from the build text alone: size from "9x7" / "9x8x7" in the text, else 9x8x9; kind words become conditioning tags. */
	public static String fromText(String text, long seed) {
		String t = text.toLowerCase(Locale.ROOT);
		int sx = 9, sy = 8, sz = 9;
		java.util.regex.Matcher m = SIZE.matcher(t);
		if (m.find()) {
			sx = Integer.parseInt(m.group(1));
			if (m.group(3) != null) {
				sy = Integer.parseInt(m.group(2));
				sz = Integer.parseInt(m.group(3));
			} else
				sz = Integer.parseInt(m.group(2));
		}
		java.util.regex.Matcher f = FLOORS.matcher(t);
		if (f.find() && (m.reset().find() ? m.group(3) == null : true)) {
			int floors = switch (f.group(1)) {
				case "one", "1", "single" -> 1;
				case "two", "2", "double" -> 2;
				case "three", "3" -> 3;
				default -> 4;
			};
			sy = floors * 4 + 1 + (Math.min(sx, sz) + 1) / 2; // floors plus a pitched roof
		}
		List<String> words = new ArrayList<>();
		for (String k : net.mcreator.aibuilder.builder.talk.PlannerSpec.KINDS)
			if (t.matches(".*\\b" + k + "\\b.*")) {
				words.add(k);
				if (k.equals("tower") || k.equals("lighthouse"))
					sy = Math.max(sy, 2 * Math.max(sx, sz));
				break;
			}
		return plan(words.isEmpty() ? "generated build" : "generated " + words.get(0), text, words, sx, sy, sz, Map.of(), seed);
	}

	/** Plan JSON for a talk spec. text is the player's words (or the spec's description). */
	public static String fromSpec(JsonObject spec, String text, long seed) {
		int fx = 9, fz = 9;
		if (spec.has("footprint") && spec.get("footprint").isJsonArray() && spec.getAsJsonArray("footprint").size() == 2) {
			fx = spec.getAsJsonArray("footprint").get(0).getAsInt();
			fz = spec.getAsJsonArray("footprint").get(1).getAsInt();
		}
		int floors = spec.has("floors") && spec.get("floors").isJsonPrimitive() ? Math.max(1, spec.get("floors").getAsInt()) : 1;
		String roof = str(spec, "roof");
		int roofHeight = switch (roof) {
			case "gable", "hip", "pyramid", "dome" -> (Math.min(fx, fz) + 1) / 2;
			case "flat" -> 1;
			default -> 0;
		};
		int sy = floors * 4 + 1 + roofHeight;
		if (str(spec, "kind").equals("tower") || str(spec, "kind").equals("lighthouse"))
			sy = Math.max(sy, 2 * Math.max(fx, fz));
		List<String> words = new ArrayList<>();
		for (String k : List.of("kind", "roof"))
			if (!str(spec, k).isEmpty() && !str(spec, k).equals("none") && !str(spec, k).equals("other"))
				words.add(str(spec, k));
		if (spec.has("features") && spec.get("features").isJsonArray())
			for (JsonElement e : spec.getAsJsonArray("features")) {
				String w = FEATURE_WORDS.get(e.getAsString());
				if (w != null && !words.contains(w))
					words.add(w);
			}
		Map<String, String> style = new LinkedHashMap<>();
		if (spec.has("style") && spec.get("style").isJsonObject())
			for (Map.Entry<String, JsonElement> e : spec.getAsJsonObject("style").entrySet())
				if (e.getValue().isJsonPrimitive())
					style.put(e.getKey(), e.getValue().getAsString());
		String name = str(spec, "kind").isEmpty() ? "generated build" : "generated " + str(spec, "kind");
		return plan(name, text, words, fx, sy, fz, style, seed);
	}

	/** Plan JSON with one generate op. */
	public static String plan(String name, String prompt, List<String> words, int sx, int sy, int sz, Map<String, String> style, long seed) {
		int g = 32;
		VoxelGenerator gen = VoxelGenerator.get();
		if (gen != null)
			g = gen.grid;
		JsonObject op = new JsonObject();
		op.addProperty("op", "generate");
		op.addProperty("prompt", prompt);
		JsonArray size = new JsonArray();
		size.add(Math.max(3, Math.min(g, sx)));
		size.add(Math.max(3, Math.min(g, sy)));
		size.add(Math.max(3, Math.min(g, sz)));
		op.add("size", size);
		if (!words.isEmpty()) {
			JsonArray t = new JsonArray();
			words.forEach(t::add);
			op.add("tags", t);
		}
		if (!style.isEmpty()) {
			JsonObject st = new JsonObject();
			style.forEach(st::addProperty);
			op.add("style", st);
		}
		op.addProperty("seed", seed);
		JsonObject root = new JsonObject();
		root.addProperty("name", name);
		root.addProperty("design", "voxel generator: " + prompt);
		JsonArray ops = new JsonArray();
		ops.add(op);
		root.add("ops", ops);
		return root.toString();
	}

	/** Seed for a new generation: the config seed if set, else random. */
	public static long newSeed() {
		long s = AIBuilderConfig.get().seed;
		return s >= 0 ? s : new Random().nextInt(1_000_000);
	}

	/** Added to the plan model's system prompt when the generator is installed. */
	public static String promptSection() {
		if (!AIBuilderConfig.get().useGenerator || !VoxelGenerator.available())
			return "";
		return """


				## Voxel generator op
				For an ordinary building without redstone (house, cabin, tower, shop...) you may let the voxel generator design it:
				{"op":"generate","prompt":"cozy spruce cabin with a porch","size":[x,y,z],"origin":[0,0,0],"style":{"wall":"spruce_planks","roof":"dark_oak_planks","floor":"oak_planks","frame":"spruce_log","glass":"glass","accent":"cobblestone"},"seed":1}
				size is at most 32 per axis. style picks the materials (missing roles get defaults). The result faces south and starts at origin.
				You can add other ops after it (they overwrite blocks), for example a redstone module next to the building. Keep "seed" when you edit the plan so the building stays the same.""";
	}

	private static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim().toLowerCase(Locale.ROOT) : "";
	}
}
