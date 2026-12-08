package net.mcreator.aibuilder.builder.talk;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.BuilderManager;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clarifying questions for vague build requests (task D, 6 Dec 2026). Java decides whether to ask, from the player's own
 * words (rule "words" of misc/eval/clarify_eval.py: the kind the planner picks hides vague requests, e.g. "build a home"
 * became a cottage): no kind of build named -> ask the kind; only a generic house/home/castle/tower/base with no detail ->
 * ask size and style; "redstone" without saying what it does -> ask what it should do. At most 2 questions per build.
 * Questions and their clickable options are fixed Java templates (the model chose a "clarify" action for only 7 of 30
 * vague requests in the eval). The planner's spec is kept as a draft per player; answers (typed or clicked) are merged into
 * it. "just build it" / "surprise me" or no answer for 60 s builds the draft as it is. Config {@code clarify}: ask | draft | off.
 */
public final class Clarify {
	static final int MAX_QUESTIONS = 2;
	static final long TIMEOUT_MS = 60_000;

	static final class Draft {
		final JsonObject spec;
		String text, said;
		final List<String> fields;
		int asked;
		long deadline;
		boolean changed;

		Draft(JsonObject spec, String text, String said, List<String> fields) {
			this.spec = spec;
			this.text = text;
			this.said = said;
			this.fields = fields;
		}
	}

	private static final Map<UUID, Draft> PENDING = new ConcurrentHashMap<>();
	/** Players whose next build request is a re-plan with their answer in it: never ask again for that one. */
	private static final Set<UUID> NO_ASK = ConcurrentHashMap.newKeySet();

	private Clarify() {
	}

	// ------------------------------------------------------------------ the rule

	private static Pattern words(String alternatives) {
		return Pattern.compile("\\b(" + alternatives + ")\\b", Pattern.CASE_INSENSITIVE);
	}

	static final Pattern SIZE = words("small|little|tiny|big|large|huge|giant|massive|tall|short|wide|long|compact|medium|\\d+\\s*(x|by)\\s*\\d+|\\d+\\s*blocks?");
	static final Pattern STYLE = words("oak|spruce|birch|jungle|acacia|dark oak|mangrove|cherry|bamboo|crimson|warped|stone|cobble\\w*|mossy|brick\\w*|sandstone|"
			+ "deepslate|blackstone|quartz|prismarine|terracotta|concrete|wood|wooden|log|logs|glass|red|white|black|gr[ae]y|blue|green|yellow|"
			+ "medieval|modern|rustic|japanese|nordic|desert|fantasy|gothic");
	static final Pattern FLOORS = words("story|stories|storey|storeys|floors?|levels?");
	static final Pattern ROOF = words("roof|roofs");
	static final Pattern FEATURES = words("door|windows?|chimney|porch|balcony|fence|garden|path|bed|storage|chests?|crafting|furnace|lights?|lamps?|torches|"
			+ "stairs|basement|bell|water|counter");
	static final Pattern KIND = words("(?:house|home|cabin|watchtower|towers|cottage|hut|tower|bridge|barn|shop|market|church|chapel|temple|castle|fort|"
			+ "fortress|wall|gate|well|pool|fountain|pond|windmill|lighthouse|shelter|farm|garden|statue|mansion|manor|villa|village|keep)(?:e?s)?");
	static final Pattern GENERIC = words("house|houses|home|building|castle|tower|base|place|something|thing");
	static final Pattern CIRCUIT = words("door|doors|lamp|lamps|light|lights|clock|lever|levers|button|flip[- ]?flop|pulse|sorter|piston|pistons|elevator|farm|"
			+ "and|or|xor|not|gate|gates|counter|lock|tnt|dispenser|trapdoor");
	static final Pattern REDSTONE_ONLY = words("lamp|lamps|lever|levers|piston|pistons|clock|flip[- ]?flop|pulse|sorter|redstone");

	/** The fields to ask about for these words, most important first; empty when the request is clear enough. */
	public static List<String> missing(String said) {
		if (words("redstone").matcher(said).find())
			return CIRCUIT.matcher(said).find() ? List.of() : List.of("logic");
		if (REDSTONE_ONLY.matcher(said).find())
			return List.of();
		if (!KIND.matcher(said).find())
			return List.of("kind");
		boolean details = SIZE.matcher(said).find() || STYLE.matcher(said).find() || FLOORS.matcher(said).find() || ROOF.matcher(said).find()
				|| FEATURES.matcher(said).find();
		boolean specific = KIND.matcher(GENERIC.matcher(said).replaceAll("")).find();
		return details || specific ? List.of() : List.of("size", "style");
	}

	static String mode() {
		String m = AIBuilderConfig.get().clarify;
		return m == null ? "ask" : m.trim().toLowerCase(Locale.ROOT);
	}

	/**
	 * Would Jen ask before building this? (Then her planner reply, which already promises a build, is not spoken.) Never
	 * for a benchmark run, a saved design, a re-plan that already carries an answer, or with {@code clarify} off.
	 */
	public static boolean wouldAsk(ServerPlayer player, @Nullable JsonObject spec, String said, boolean benchmark) {
		if (benchmark || spec == null || !mode().equals("ask") || NO_ASK.contains(player.getUUID()))
			return false;
		if (spec.has("library") && spec.get("library").isJsonPrimitive() && !spec.get("library").getAsString().isBlank())
			return false;
		return !missing(said).isEmpty();
	}

	/**
	 * Called with every planner build. Returns true when Clarify took over (a question was asked, or in draft mode the build
	 * was started and quick edits offered); false: build as usual.
	 */
	public static boolean intercept(ServerPlayer player, @Nullable JsonObject spec, String text, String said, boolean benchmark) {
		UUID id = player.getUUID();
		if (NO_ASK.remove(id) || benchmark || spec == null)
			return false;
		if (spec.has("library") && spec.get("library").isJsonPrimitive() && !spec.get("library").getAsString().isBlank())
			return false;
		List<String> fields = missing(said);
		String mode = mode();
		if (fields.isEmpty() || mode.equals("off"))
			return false;
		if (mode.equals("draft")) {
			BuildRouter.build(player, spec, text, said);
			offerEdits(player, spec, fields);
			return true;
		}
		Draft d = new Draft(spec.deepCopy(), text, said, new ArrayList<>(fields));
		PENDING.put(id, d);
		ask(player, d);
		return true;
	}

	public static boolean pending(ServerPlayer player) {
		return PENDING.containsKey(player.getUUID());
	}

	// ------------------------------------------------------------------ questions

	private static String kindOf(Draft d) {
		String k = PlannerSpec.str(d.spec, "kind");
		return k.isEmpty() || k.equals("other") ? "build" : k;
	}

	private static void ask(ServerPlayer player, Draft d) {
		String field = d.fields.get(0);
		d.asked++;
		d.deadline = System.currentTimeMillis() + TIMEOUT_MS;
		String kind = kindOf(d);
		String question = switch (field) {
			case "kind" -> "What should I build?";
			case "size" -> "How big should the " + kind + " be?";
			case "style" -> "What should the " + kind + " be made of?";
			default -> "What should the redstone do?";
		};
		BuilderManager.say(player, question);
		player.sendSystemMessage(optionLine(options(field, kind), "/aibuild answer ", true));
	}

	static List<String> options(String field, String kind) {
		return switch (field) {
			case "kind" -> List.of("a house", "a tower", "a castle", "a cabin");
			case "size" -> List.of("small", "medium", "large");
			case "style" -> List.of("castle", "tower", "lighthouse", "windmill", "wall", "gate", "pool", "fountain").contains(kind)
					? List.of("stone bricks", "cobblestone", "deepslate", "sandstone")
					: List.of("oak", "spruce", "dark oak", "stone bricks");
			default -> List.of("a lamp that turns on with a lever", "a 2x2 piston door", "a clock", "a T flip-flop");
		};
	}

	/** "[a] [b] [c] [surprise me]" as clickable chat components that run {@code command + option}. */
	private static Component optionLine(List<String> options, String command, boolean surprise) {
		MutableComponent line = Component.literal("  ");
		for (String o : options)
			line.append(button(o, command + o, ChatFormatting.GREEN)).append(" ");
		if (surprise)
			line.append(button("surprise me", command + "surprise me", ChatFormatting.GOLD)).append(" ");
		line.append(Component.literal("(or type your answer)").withStyle(ChatFormatting.GRAY));
		return line;
	}

	private static Component button(String label, String command, ChatFormatting color) {
		return Component.literal("[" + label + "]").withStyle(s -> s.withColor(color)
				.withClickEvent(new ClickEvent.RunCommand(command))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal(command))));
	}

	/** Draft mode: the build already started; offer quick changes for what the player left open. */
	private static void offerEdits(ServerPlayer player, JsonObject spec, List<String> fields) {
		String kind = PlannerSpec.str(spec, "kind");
		List<String> edits = new ArrayList<>();
		for (String f : fields) {
			switch (f) {
				case "size" -> edits.addAll(List.of("make it bigger", "make it smaller"));
				case "style" -> {
					for (String m : options("style", kind))
						if (edits.size() < 4)
							edits.add("use " + m);
				}
				default -> {
				}
			}
		}
		if (edits.isEmpty())
			return;
		BuilderManager.say(player, "I picked the details myself. Quick changes:");
		player.sendSystemMessage(optionLine(edits.subList(0, Math.min(4, edits.size())), "/aibuild edit ", false));
	}

	// ------------------------------------------------------------------ answers

	private static final Pattern DEFAULTS = Pattern.compile("^(just build it|build it|surprise me|you choose|you pick|whatever|anything|any|"
			+ "doesn'?t matter|i don'?t care|up to you|default|defaults)[.!]*$", Pattern.CASE_INSENSITIVE);
	private static final Pattern DROP = Pattern.compile("^(cancel|never ?mind|forget it|no|stop)[.!]*$", Pattern.CASE_INSENSITIVE);
	private static final Pattern OTHER_COMMAND = Pattern.compile("^(follow|follow me|stay|stay here|wait|come|come here|come back|undo|status|"
			+ "test|retest|what are you doing)\\b.*", Pattern.CASE_INSENSITIVE);

	/**
	 * A typed or clicked answer. Returns false when this player has no question open or the message is clearly something
	 * else (then the draft is dropped and the message is handled as usual).
	 */
	public static boolean answer(ServerPlayer player, String text) {
		UUID id = player.getUUID();
		Draft d = PENDING.get(id);
		if (d == null)
			return false;
		String a = text.trim().replaceAll("^(?i)(" + Pattern.quote(AIBuilderConfig.get().chatTrigger) + ")\\b[\\s,:!]*", "").trim();
		if (a.isEmpty())
			return true;
		if (OTHER_COMMAND.matcher(a).matches()) {
			PENDING.remove(id);
			return false;
		}
		if (DROP.matcher(a).matches()) {
			PENDING.remove(id);
			BuilderManager.say(player, "Okay, I won't build it.");
			return true;
		}
		if (DEFAULTS.matcher(a).matches()) {
			BuilderManager.say(player, "Okay, I'll pick the rest myself.");
			finish(player, d);
			return true;
		}
		String field = d.fields.remove(0);
		if (!apply(d, field, a)) {
			// a free answer the templates don't cover: plan again with it, without asking again
			PENDING.remove(id);
			NO_ASK.add(id);
			TalkManager.talk(player, d.said + " (" + a + ")", true);
			return true;
		}
		d.changed = true;
		d.said = d.said + " " + a;
		if (field.equals("kind")) { // now that the kind is known, it may still be a bare "a house": size and style next
			d.fields.clear();
			d.fields.addAll(missing(d.said));
			d.fields.remove("kind");
		}
		if (!d.fields.isEmpty() && d.asked < MAX_QUESTIONS)
			ask(player, d);
		else
			finish(player, d);
		return true;
	}

	private static void finish(ServerPlayer player, Draft d) {
		PENDING.remove(player.getUUID());
		BuildRouter.build(player, d.spec, d.changed ? PlannerSpec.describe(d.spec) : d.text, d.said);
	}

	/** Called every server tick: an unanswered question builds the draft as it is after 60 s. */
	public static void tick(MinecraftServer server) {
		if (PENDING.isEmpty())
			return;
		long now = System.currentTimeMillis();
		for (Map.Entry<UUID, Draft> e : new ArrayList<>(PENDING.entrySet()))
			if (now > e.getValue().deadline) {
				ServerPlayer p = server.getPlayerList().getPlayer(e.getKey());
				if (p == null) {
					PENDING.remove(e.getKey());
					continue;
				}
				BuilderManager.say(p, "No answer, so I'll pick the rest myself.");
				finish(p, e.getValue());
			}
	}

	public static void clearAll() {
		PENDING.clear();
		NO_ASK.clear();
	}

	// ------------------------------------------------------------------ merging an answer into the draft

	/** Kind words and the spec kind they mean. */
	private static final Map<String, String> KIND_WORDS = new LinkedHashMap<>();
	/** Defaults per kind: footprint w, d, floors, roof. */
	private static final Map<String, Object[]> KIND_DEFAULTS = new LinkedHashMap<>();
	/** Material word -> style slots. */
	private static final Map<String, String[]> MATERIALS = new LinkedHashMap<>();

	static {
		for (String k : PlannerSpec.KINDS)
			KIND_WORDS.put(k, k);
		KIND_WORDS.putAll(Map.of("home", "house", "mansion", "house", "manor", "house", "villa", "house", "hut", "cabin", "watchtower", "tower",
				"fort", "castle", "fortress", "castle", "chapel", "church", "market", "shop"));
		KIND_WORDS.put("pond", "pool");
		KIND_DEFAULTS.put("house", new Object[]{9, 7, 1, "gable"});
		KIND_DEFAULTS.put("cabin", new Object[]{7, 5, 1, "gable"});
		KIND_DEFAULTS.put("cottage", new Object[]{7, 7, 1, "gable"});
		KIND_DEFAULTS.put("tower", new Object[]{5, 5, 3, "pyramid"});
		KIND_DEFAULTS.put("castle", new Object[]{40, 40, 2, "flat"});
		KIND_DEFAULTS.put("barn", new Object[]{11, 9, 1, "gable"});
		KIND_DEFAULTS.put("shop", new Object[]{7, 7, 1, "gable"});
		KIND_DEFAULTS.put("church", new Object[]{9, 13, 1, "gable"});
		KIND_DEFAULTS.put("temple", new Object[]{11, 11, 1, "pyramid"});
		KIND_DEFAULTS.put("windmill", new Object[]{7, 7, 2, "pyramid"});
		KIND_DEFAULTS.put("lighthouse", new Object[]{5, 5, 4, "dome"});
		KIND_DEFAULTS.put("shelter", new Object[]{5, 5, 1, "flat"});
		KIND_DEFAULTS.put("bridge", new Object[]{15, 5, 1, "none"});
		KIND_DEFAULTS.put("well", new Object[]{3, 3, 1, "none"});
		KIND_DEFAULTS.put("pool", new Object[]{9, 7, 1, "none"});
		KIND_DEFAULTS.put("fountain", new Object[]{7, 7, 1, "none"});
		KIND_DEFAULTS.put("garden", new Object[]{9, 9, 1, "none"});
		for (String w : List.of("oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "mangrove", "cherry"))
			MATERIALS.put(w.replace('_', ' '), new String[]{w + "_planks", w + "_log", w + "_stairs", w + "_planks"});
		MATERIALS.put("stone brick", new String[]{"stone_bricks", "cobblestone", "stone_brick_stairs", "polished_andesite"});
		MATERIALS.put("cobblestone", new String[]{"cobblestone", "stone_bricks", "cobblestone_stairs", "cobblestone"});
		MATERIALS.put("mossy", new String[]{"mossy_cobblestone", "cobblestone", "mossy_cobblestone_stairs", "cobblestone"});
		MATERIALS.put("deepslate", new String[]{"deepslate_bricks", "polished_deepslate", "deepslate_brick_stairs", "polished_deepslate"});
		MATERIALS.put("sandstone", new String[]{"sandstone", "cut_sandstone", "sandstone_stairs", "smooth_sandstone"});
		MATERIALS.put("brick", new String[]{"bricks", "stone_bricks", "brick_stairs", "oak_planks"});
		MATERIALS.put("quartz", new String[]{"quartz_block", "quartz_pillar", "quartz_stairs", "smooth_quartz"});
		MATERIALS.put("blackstone", new String[]{"polished_blackstone_bricks", "blackstone", "blackstone_stairs", "polished_blackstone"});
		MATERIALS.put("stone", new String[]{"stone_bricks", "cobblestone", "stone_brick_stairs", "stone"});
		MATERIALS.put("wood", new String[]{"oak_planks", "oak_log", "oak_stairs", "oak_planks"});
	}

	/** Merges a typed or clicked answer into the draft; false when the templates can't read it. */
	static boolean apply(Draft d, String field, String answer) {
		String a = answer.toLowerCase(Locale.ROOT);
		JsonObject spec = d.spec;
		switch (field) {
			case "kind" -> {
				Matcher m = KIND.matcher(a);
				if (!m.find())
					return false;
				String w = m.group(1).toLowerCase(Locale.ROOT);
				String kind = KIND_WORDS.getOrDefault(w, KIND_WORDS.getOrDefault(w.replaceAll("es$", ""), KIND_WORDS.getOrDefault(w.replaceAll("s$", ""), "house")));
				if (kind.equals("redstone"))
					return false;
				spec.addProperty("kind", kind);
				Object[] def = KIND_DEFAULTS.getOrDefault(kind, KIND_DEFAULTS.get("house"));
				setFootprint(spec, (Integer) def[0], (Integer) def[1]);
				spec.addProperty("floors", (Integer) def[2]);
				spec.addProperty("roof", (String) def[3]);
				return true;
			}
			case "size" -> {
				Matcher n = Pattern.compile("(\\d+)\\s*(?:x|by)\\s*(\\d+)").matcher(a);
				int[] fp = footprint(spec);
				if (n.find()) {
					setFootprint(spec, Integer.parseInt(n.group(1)), Integer.parseInt(n.group(2)));
					return true;
				}
				double f = a.matches(".*\\b(tiny|small|little)\\b.*") ? 0.7 : a.matches(".*\\b(medium|normal)\\b.*") ? 1.0
						: a.matches(".*\\b(huge|giant|massive)\\b.*") ? 2.2 : a.matches(".*\\b(large|big)\\b.*") ? 1.5 : -1;
				if (f < 0)
					return false;
				String kind = PlannerSpec.str(spec, "kind");
				Object[] def = KIND_DEFAULTS.get(kind);
				int w = def != null ? (Integer) def[0] : fp[0], dd = def != null ? (Integer) def[1] : fp[1];
				setFootprint(spec, (int) Math.round(w * f), (int) Math.round(dd * f));
				if (f > 1.4 && spec.has("floors") && spec.get("floors").isJsonPrimitive() && !List.of("castle", "pool", "fountain").contains(kind))
					spec.addProperty("floors", Math.min(4, spec.get("floors").getAsInt() + 1));
				return true;
			}
			case "style" -> {
				String[] slots = null;
				int best = 0; // the longest material named wins ("dark oak" over "oak", "stone brick" over "stone")
				for (Map.Entry<String, String[]> e : MATERIALS.entrySet())
					if (e.getKey().length() > best && Pattern.compile("\\b" + Pattern.quote(e.getKey())).matcher(a).find()) {
						slots = e.getValue();
						best = e.getKey().length();
					}
				if (slots == null)
					return false;
				JsonObject style = new JsonObject();
				style.addProperty("wall", slots[0]);
				style.addProperty("frame", slots[1]);
				style.addProperty("roof", slots[2]);
				style.addProperty("floor", slots[3]);
				JsonObject old = spec.has("style") && spec.get("style").isJsonObject() ? spec.getAsJsonObject("style") : new JsonObject();
				for (String keep : List.of("glass", "accent"))
					if (old.has(keep))
						style.add(keep, old.get(keep));
				spec.add("style", style);
				return true;
			}
			default -> {
				return false; // what a redstone build should do is planned again with the answer
			}
		}
	}

	private static int[] footprint(JsonObject spec) {
		if (spec.has("footprint") && spec.get("footprint").isJsonArray() && spec.getAsJsonArray("footprint").size() == 2)
			return new int[]{spec.getAsJsonArray("footprint").get(0).getAsInt(), spec.getAsJsonArray("footprint").get(1).getAsInt()};
		return new int[]{9, 7};
	}

	private static void setFootprint(JsonObject spec, int w, int d) {
		int max = Math.max(3, AIBuilderConfig.get().maxSize);
		JsonArray fp = new JsonArray();
		fp.add(Math.max(3, Math.min(max, w)));
		fp.add(Math.max(3, Math.min(max, d)));
		spec.add("footprint", fp);
	}

	private static final Pattern FLOOR_COUNT = Pattern.compile("\\b(\\d|one|two|three|four)[- ]?(?:story|stories|storey|storeys|floors?|levels?)\\b",
			Pattern.CASE_INSENSITIVE);

	/**
	 * A spec from words alone, for a planner answer with action "build" and a "prompt" but no "spec" (fix of 7 Dec 2026: the
	 * 9B sometimes leaves the spec out; that used to end in "I didn't quite get what to build"). Kind, footprint, floors, roof
	 * and style come from the same word lists as the questions; redstone words give kind "redstone". Null when the words name
	 * no kind, size or material at all.
	 */
	public static @Nullable JsonObject specFromText(String text) {
		String a = text == null ? "" : text.toLowerCase(Locale.ROOT);
		if (a.isBlank())
			return null;
		JsonObject spec = new JsonObject();
		spec.add("style", new JsonObject());
		spec.add("features", new JsonArray());
		spec.add("modules", new JsonArray());
		spec.addProperty("logic", "");
		spec.addProperty("library", "");
		spec.addProperty("place", "here");
		if (words("redstone").matcher(a).find() || REDSTONE_ONLY.matcher(a).find() && !KIND.matcher(a).find()) {
			spec.addProperty("kind", "redstone");
			setFootprint(spec, 5, 5);
			spec.addProperty("floors", 1);
			spec.addProperty("roof", "none");
			return spec;
		}
		Draft d = new Draft(spec, text, text, new ArrayList<>());
		boolean kind = apply(d, "kind", a);
		boolean size = SIZE.matcher(a).find();
		boolean style = STYLE.matcher(a).find();
		if (!kind && !size && !style)
			return null;
		if (!kind)
			apply(d, "kind", "house");
		if (size)
			apply(d, "size", a);
		if (style)
			apply(d, "style", a);
		Matcher f = FLOOR_COUNT.matcher(a);
		if (f.find()) {
			String n = f.group(1).toLowerCase(Locale.ROOT);
			int floors = switch (n) {
				case "one" -> 1;
				case "two" -> 2;
				case "three" -> 3;
				case "four" -> 4;
				default -> Integer.parseInt(n);
			};
			spec.addProperty("floors", Math.max(1, Math.min(4, floors)));
		}
		for (String r : PlannerSpec.ROOFS)
			if (!r.equals("none") && Pattern.compile("\\b" + r + "\\b").matcher(a).find())
				spec.addProperty("roof", r);
		JsonArray features = spec.getAsJsonArray("features");
		for (String feat : PlannerSpec.FEATURES)
			if (Pattern.compile("\\b" + feat.replace('_', ' ').replaceAll("s$", "") + "s?\\b").matcher(a).find())
				features.add(feat);
		return spec;
	}

	/** For tests: the questions Jen would ask about these words (field names), without a player. */
	public static List<String> questionsFor(String said) {
		List<String> m = missing(said);
		return m.subList(0, Math.min(MAX_QUESTIONS, m.size()));
	}
}
