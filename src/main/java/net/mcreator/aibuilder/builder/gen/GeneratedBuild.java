package net.mcreator.aibuilder.builder.gen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.mcreator.aibuilder.builder.AIBuilderConfig;

import org.jspecify.annotations.Nullable;

import java.util.*;

/** Builds plan JSON with one "generate" op, from a planner spec or from a prompt and size (used by BuildRouter, offline builds and /aibuild generate). */
public final class GeneratedBuild {
	/** Spec features -> the feature words the voxel export puts in the conditioning (see text_tokens in misc/train/voxel/data.py). */
	private static final Map<String, String> FEATURE_WORDS = Map.of("bed", "feature_beds", "door", "feature_doors", "storage", "feature_containers",
			"crafting", "feature_workstations", "furnace", "feature_workstations", "lights", "feature_lights");
	private GeneratedBuild() {
	}

	/** Words that mean the request needs redstone or something else the generator can't make (offline builds only). */
	private static final java.util.regex.Pattern REDSTONE_WORDS = java.util.regex.Pattern.compile(
			"\\b(redstone|piston|pistons|lever|button|repeater|comparator|observer|hopper|dispenser|dropper|circuit|contraption|clock|"
					+ "flip ?flop|t ?flip|latch|logic gate|and gate|or gate|xor|tnt|rail|minecart|automatic|auto|farm|elevator|trap|sorter|statue)\\b");
	/** "9x7" (footprint x by z) or "9x8x7" (x, y, z). */
	private static final java.util.regex.Pattern SIZE = java.util.regex.Pattern.compile("\\b(\\d{1,2})\\s*[x×by ]+\\s*(\\d{1,2})(?:\\s*[x×by ]+\\s*(\\d{1,2}))?\\b");

	private static final java.util.regex.Pattern FLOORS = java.util.regex.Pattern.compile("\\b(one|two|three|four|single|double|[1-4])[ -]?(story|storey|stories|floors?|level)\\b");

	/** Pools, fountains and ponds: the planner has no kind for them (it picks "shelter" or "other"). */
	private static final java.util.regex.Pattern POOL_WORDS = java.util.regex.Pattern.compile("\\b(pool|pools|swimming|fountain|fountains|pond|ponds|basin|moat)\\b");
	/** Kinds that steer the generator toward a house; dropped for a pool request. */
	private static final Set<String> HOUSE_KINDS = Set.of("house", "cabin", "cottage", "shelter", "other", "barn", "shop");

	/** The pool word in the text ("pool", "fountain"...), or null. */
	static @Nullable String poolWord(String text) {
		java.util.regex.Matcher m = POOL_WORDS.matcher(text.toLowerCase(Locale.ROOT));
		return m.find() ? m.group(1).replaceAll("s$", "").replace("swimming", "pool") : null;
	}

	/** For an offline build (no planner): true if the generator is installed and the text names no redstone. */
	public static boolean suitsText(String text) {
		if (!VoxelGenerator.available())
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
		String pool = poolWord(t);
		if (pool != null) { // conditioning like the water builds in training; low unless a size was given
			words.removeIf(HOUSE_KINDS::contains);
			words.add(0, "water");
			words.add(pool);
			if (!SIZE.matcher(t).find())
				sy = pool.equals("fountain") ? 5 : 4;
		}
		return plan(words.isEmpty() ? "generated build" : "generated " + (pool != null ? pool : words.get(0)), text, words, sx, sy, sz, Map.of(), seed);
	}

	/** Plan JSON for a planner spec (one generated build). text is the player's words (or the spec's description). */
	public static String fromSpec(JsonObject spec, String text, long seed) {
		JsonObject op = generateOp(spec, text, seed);
		String pool = poolWord(text);
		String name = pool != null ? "generated " + pool : str(spec, "kind").isEmpty() ? "generated build" : "generated " + str(spec, "kind");
		return wrap(name, text, op);
	}

	/** Height of a spec's build: floors of 4 blocks, a floor layer, the roof; towers at least twice as tall as wide. */
	public static int height(String kind, int fx, int fz, int floors, String roof) {
		int roofHeight = switch (roof) {
			case "gable", "hip", "pyramid", "dome" -> (Math.min(fx, fz) + 1) / 2;
			case "flat" -> 1;
			default -> 0;
		};
		int sy = Math.max(1, floors) * 4 + 1 + roofHeight;
		if (kind.equals("tower") || kind.equals("lighthouse"))
			sy = Math.max(sy, 2 * Math.max(fx, fz));
		return sy;
	}

	/** One "generate" op (origin 0,0,0) for a spec or a part spec: size from footprint/floors/roof, tags from kind/roof/features. */
	public static JsonObject generateOp(JsonObject spec, String prompt, long seed) {
		int fx = 9, fz = 9;
		if (spec.has("footprint") && spec.get("footprint").isJsonArray() && spec.getAsJsonArray("footprint").size() == 2) {
			fx = spec.getAsJsonArray("footprint").get(0).getAsInt();
			fz = spec.getAsJsonArray("footprint").get(1).getAsInt();
		}
		int floors = spec.has("floors") && spec.get("floors").isJsonPrimitive() ? Math.max(1, spec.get("floors").getAsInt()) : 1;
		int sy = height(str(spec, "kind"), fx, fz, floors, str(spec, "roof"));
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
		String pool = poolWord(prompt);
		if (pool != null) { // a pool or fountain: water conditioning, low, big enough for a rim around the water
			words.removeIf(HOUSE_KINDS::contains);
			words.remove("gable");
			words.remove("flat");
			words.add(0, "water");
			words.add(pool);
			sy = pool.equals("fountain") ? 5 : 4;
			fx = Math.max(fx, 6);
			fz = Math.max(fz, 6);
		}
		Map<String, String> style = new LinkedHashMap<>();
		if (spec.has("style") && spec.get("style").isJsonObject())
			for (Map.Entry<String, JsonElement> e : spec.getAsJsonObject("style").entrySet())
				if (e.getValue().isJsonPrimitive())
					style.put(e.getKey(), e.getValue().getAsString());
		return op(prompt, words, fx, sy, fz, style, seed);
	}

	/** Plan JSON with one generate op. */
	public static String plan(String name, String prompt, List<String> words, int sx, int sy, int sz, Map<String, String> style, long seed) {
		return wrap(name, prompt, op(prompt, words, sx, sy, sz, style, seed));
	}

	/** {"name", "design", "ops": [op]} */
	public static String wrap(String name, String prompt, JsonObject op) {
		JsonObject root = new JsonObject();
		root.addProperty("name", name);
		root.addProperty("design", "voxel generator: " + prompt);
		JsonArray ops = new JsonArray();
		ops.add(op);
		root.add("ops", ops);
		return root.toString();
	}

	/** One generate op; sizes are clamped to the generator's grid. */
	public static JsonObject op(String prompt, List<String> words, int sx, int sy, int sz, Map<String, String> style, long seed) {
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
		return op;
	}

	/** Seed for a new generation: the config seed if set, else random. */
	public static long newSeed() {
		long s = AIBuilderConfig.get().seed;
		return s >= 0 ? s : new Random().nextInt(1_000_000);
	}

	private static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim().toLowerCase(Locale.ROOT) : "";
	}
}
