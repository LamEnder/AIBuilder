package net.mcreator.aibuilder.builder.talk;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.builder.BuilderManager.Built;
import net.mcreator.aibuilder.builder.BuilderManager.Mode;
import net.mcreator.aibuilder.builder.BuilderManager.PlacedBuild;
import net.mcreator.aibuilder.builder.BuilderManager.Placement;
import net.mcreator.aibuilder.builder.bench.RunTrace;
import net.mcreator.aibuilder.builder.gen.ComposedBuild;
import net.mcreator.aibuilder.builder.gen.GeneratedBuild;
import net.mcreator.aibuilder.builder.gen.Layout;
import net.mcreator.aibuilder.builder.gen.VoxelGenerator;
import net.mcreator.aibuilder.builder.library.BlueprintLibrary;
import net.mcreator.aibuilder.builder.llm.LlmClient;
import net.mcreator.aibuilder.builder.llm.LlmClient.Message;
import net.mcreator.aibuilder.builder.llm.ModelStatus;
import net.mcreator.aibuilder.builder.redstone.LogicCompiler;
import net.mcreator.aibuilder.builder.redstone.LogicSpec;
import net.mcreator.aibuilder.entity.JenEntity;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns the planner's spec into a build (decided 6 Dec 2026: no model writes blocks). Routes, in order:
 * <ol>
 * <li>a saved library design the player named (spec "library", or the name in their words),</li>
 * <li>redstone: the logic compiler (spec "logic") or a saved module (spec "modules"),</li>
 * <li>a big build (over 32 blocks on a side, or a castle, village, manor... in the player's words; Java decides): a second
 * planner call writes a layout of parts and {@code gen/ComposedBuild} puts the generated parts together,</li>
 * <li>the voxel generator for every other kind it can make,</li>
 * <li>otherwise Jen says she can't build that yet and offers the closest library designs.</li>
 * </ol>
 * Edits send the current spec and the change to the planner and get a new spec back: a style-only change is repainted over
 * the old build (same seed, same shape), anything else is regenerated with the same seed and replaces it.
 */
public final class BuildRouter {
	/** Kinds the voxel generator is not meant for. */
	private static final Set<String> NOT_GENERATED = Set.of("farm", "statue");

	private BuildRouter() {
	}

	/** {@code text}: one-line description (the planner's "prompt"); {@code said}: the player's own words. */
	public static void build(ServerPlayer player, @Nullable JsonObject spec, String text, String said) {
		RunTrace trace = trace(player);
		// 1. a saved design the player asked for by name
		BlueprintLibrary.Entry named = null;
		if (spec != null && !str(spec, "library").isEmpty())
			named = BlueprintLibrary.get(str(spec, "library"));
		if (named == null)
			named = BlueprintLibrary.namedIn(said);
		if (named != null) {
			route(trace, "library");
			BuilderManager.buildBlueprint(player, named.name, null);
			return;
		}
		if (spec == null) {
			// the planner said "build" with a prompt but left the spec out: read the spec from the prompt (or the player's words)
			spec = Clarify.specFromText(text);
			if (spec == null && !said.equals(text))
				spec = Clarify.specFromText(said);
			if (spec != null) {
				AibuilderMod.LOGGER.info("[AIBuilder] no spec in the planner answer; spec from the prompt: {}", spec);
				if (trace != null)
					trace.specFromPrompt(spec);
				build(player, spec, text, said);
				return;
			}
		}
		if (spec == null) {
			route(trace, "no_spec");
			BuilderManager.say(player, "I didn't quite get what to build. Tell me what it is, e.g. \"a small spruce cabin\" or \"a lamp that's on when lever a is on and b is off\".");
			return;
		}
		String kind = str(spec, "kind");
		// fallback: if the planner picked "other"/"shelter" for a pool/fountain/pond, promote the spec kind so edits & routing agree
		if (kind.isEmpty() || kind.equals("other") || kind.equals("shelter")) {
			String water = GeneratedBuild.poolWord(text);
			if (water == null)
				water = GeneratedBuild.poolWord(said);
			if (water != null) {
				kind = water.equals("fountain") ? "fountain" : "pool";
				spec = spec.deepCopy();
				spec.addProperty("kind", kind);
				spec.addProperty("roof", "none");
			}
		}
		// 2. redstone
		if (kind.equals("redstone") || !str(spec, "logic").isEmpty()) {
			buildRedstone(player, spec, text, said, trace, Mode.NEW);
			return;
		}
		// 3. the voxel generator
		if (!VoxelGenerator.available()) {
			route(trace, "no_generator");
			String why = VoxelGenerator.loadError();
			BuilderManager.say(player, "My generator isn't installed yet, so I can't design new buildings" + (why == null || why.isBlank() ? "." : " (" + LlmClient.truncate(why, 160) + ")."));
			return;
		}
		if (Layout.isBig(said, spec)) {
			planLayout(player, spec, text, said, trace, resolvePlacement(player, spec, said));
			return;
		}
		if (NOT_GENERATED.contains(kind)) {
			unsupported(player, "a " + kind, said, trace);
			return;
		}
		Placement placement = resolvePlacement(player, spec, said);
		route(trace, "generator");
		long seed = GeneratedBuild.newSeed();
		String saying = placement != null
				? "Imagining \"" + LlmClient.truncate(text, 60) + "\" " + describeRelation(placement.relation()) + " " + placement.target().name() + "..."
				: "Imagining \"" + LlmClient.truncate(text, 80) + "\"...";
		BuilderManager.buildComputed(player, text, GeneratedBuild.fromSpec(spec, text, seed), saying,
				new Built("generator", spec, seed, text), Mode.NEW, placement);
	}

	private static void buildRedstone(ServerPlayer player, JsonObject spec, String text, String said, @Nullable RunTrace trace, Mode mode) {
		String logic = str(spec, "logic");
		if (!logic.isEmpty()) {
			LogicCompiler.Result r;
			try {
				r = LogicCompiler.compile(LogicSpec.parseText(logic));
			} catch (IllegalArgumentException e) {
				route(trace, "redstone_refused");
				BuilderManager.say(player, "I can't wire that circuit yet: " + LlmClient.truncate(e.getMessage(), 200));
				return;
			}
			route(trace, "redstone");
			AibuilderMod.LOGGER.info("[AIBuilder] redstone compiler: {} -> {} gates, {} repeaters, {}x{}; {}", logic, r.gates(), r.repeaters(), r.width(), r.length(), r.netlist());
			BuilderManager.buildComputed(player, "redstone logic: " + logic, r.planJson(),
					"Wiring \"" + logic + "\": " + r.gates() + " torch gates, " + r.repeaters() + " repeaters, " + r.width() + "x" + r.length() + " blocks.",
					new Built("redstone", spec, 0, logic), mode);
			return;
		}
		if (spec.has("modules") && spec.get("modules").isJsonArray())
			for (JsonElement m : spec.getAsJsonArray("modules")) {
				BlueprintLibrary.Entry e = BlueprintLibrary.get(m.getAsString());
				if (e != null) {
					route(trace, "library");
					BuilderManager.buildBlueprint(player, e.name, null);
					return;
				}
			}
		unsupported(player, "that redstone build", said, trace);
	}

	/** Jen can't build it: say so and offer the closest library designs. */
	private static void unsupported(ServerPlayer player, String what, String said, @Nullable RunTrace trace) {
		route(trace, "unsupported");
		List<BlueprintLibrary.Entry> close = BlueprintLibrary.search(said, 3);
		BuilderManager.say(player, "I can't build " + what + " yet." + (close.isEmpty() ? ""
				: " From my library I could build " + close.stream().map(e -> e.name).collect(Collectors.joining(", ")) + " (/aibuild library build <name>)."));
	}

	// ------------------------------------------------------------------ big builds

	/** Second planner call: the layout of a big build (template, params, part changes). */
	private static void planLayout(ServerPlayer player, JsonObject spec, String text, String said, @Nullable RunTrace trace, @Nullable Placement placement) {
		JenEntity jen = BuilderManager.findOwnedJen(player);
		int planning = jen == null ? -1 : BuilderManager.startPlanning(jen);
		if (planning < 0) {
			BuilderManager.say(player, "I'm busy right now. Say \"jen stop\" first.");
			return;
		}
		BuilderManager.say(player, "That's a big one, let me plan its parts...");
		List<Message> msgs = List.of(Message.system(Layout.PROMPT), Message.user("The player said: " + said + "\nYour build spec: " + spec));
		MinecraftServer server = player.level().getServer();
		LlmClient.complete(msgs, LlmClient.Options.of("layout", Layout.answerSchema()).withMinTokens(Layout.MAX_TOKENS).withTag(trace == null ? null : trace.runId)).whenComplete((call, err) -> server.execute(() -> {
			if (!BuilderManager.endPlanning(jen, planning))
				return; // cancelled or undone while planning
			if (err != null) {
				Throwable cause = err.getCause() != null ? err.getCause() : err;
				ModelStatus.reportFailure(server, cause);
				if (trace != null)
					trace.callFailed(cause);
				BuilderManager.say(player, "I couldn't reach my model to plan the parts: " + LlmClient.truncate(String.valueOf(cause.getMessage()), 200));
				return;
			}
			ModelStatus.reportSuccess(server);
			if (trace != null)
				trace.call(call);
			JsonObject layout = null;
			try {
				JsonElement e = JsonParser.parseString(LlmClient.extractJson(call.text()));
				if (e.isJsonObject() && e.getAsJsonObject().has("layout") && e.getAsJsonObject().get("layout").isJsonObject())
					layout = e.getAsJsonObject().getAsJsonObject("layout");
			} catch (RuntimeException ignored) {
			}
			if (layout == null) {
				route(trace, "layout_failed");
				BuilderManager.say(player, "I couldn't work out how to split that into parts. Try naming the parts, e.g. \"a castle with four towers\".");
				return;
			}
			JsonObject full = spec.deepCopy();
			full.add("layout", layout);
			compose(player, full, text, GeneratedBuild.newSeed(), Mode.NEW, trace, placement);
		}));
	}

	/** Resolves the layout of {@code spec} and builds it (NEW), repaints it (OVERLAY) or rebuilds the changed parts (DIFF). */
	private static void compose(ServerPlayer player, JsonObject spec, String text, long seed, Mode mode, @Nullable RunTrace trace, @Nullable Placement placement) {
		ComposedBuild.Planned planned;
		try {
			planned = ComposedBuild.plan(spec, spec.getAsJsonObject("layout"), text, seed);
		} catch (IllegalArgumentException e) {
			route(trace, "compose_refused");
			BuilderManager.say(player, "I can't lay that out: " + LlmClient.truncate(e.getMessage(), 200) + ".");
			return;
		}
		route(trace, "composed");
		for (String n : planned.notes())
			BuilderManager.say(player, n);
		String saying = mode == Mode.OVERLAY ? "Repainting it..." : mode == Mode.DIFF ? "Reworking the parts you changed..."
				: "Imagining " + planned.parts() + " parts (" + planned.template().replace('_', ' ') + ")... this takes a little while.";
		BuilderManager.buildComputed(player, text, planned.json(), saying, new Built("composed", spec, seed, text), mode, placement);
	}

	// ------------------------------------------------------------------ edits

	/** A change to the last build: spec edit by the planner, then repaint (style only) or regenerate with the same seed. */
	public static void edit(ServerPlayer player, String instruction) {
		JenEntity jen = BuilderManager.findOrSummonJen(player, () -> edit(player, instruction));
		if (jen == null)
			return;
		BuilderManager.Session s = BuilderManager.session(jen);
		if (s.state() != BuilderManager.State.IDLE) {
			BuilderManager.say(player, "I'm busy (" + s.state().name().toLowerCase(Locale.ROOT) + "). Say \"jen stop\" first.");
			return;
		}
		Built built = s.built();
		if (built == null) {
			BuilderManager.say(player, "There is nothing to change yet. Ask me to build something first.");
			return;
		}
		if (built.spec() == null) {
			BuilderManager.say(player, "I can't change " + (built.route().equals("library") ? "a saved design" : "that build")
					+ " piece by piece. Say \"jen undo\" and ask me for the new version instead.");
			return;
		}
		if (ModelStatus.fallbackActive()) {
			BuilderManager.say(player, "I can't change designs without my model, and it's offline right now (" + ModelStatus.describe() + ").");
			return;
		}
		RunTrace trace = s.trace();
		List<Message> msgs = List.of(Message.system(PlannerSpec.EDIT_PROMPT),
				Message.user("Current spec: " + built.spec() + "\nChange: " + instruction));
		int planning = BuilderManager.startPlanning(jen);
		BuilderManager.say(player, "Changing it: \"" + LlmClient.truncate(instruction, 80) + "\"...");
		MinecraftServer server = player.level().getServer();
		boolean hasLayout = built.spec().has("layout");
		LlmClient.complete(msgs, LlmClient.Options.of("spec_edit", PlannerSpec.editSchema(hasLayout)).withMinTokens(hasLayout ? Layout.MAX_TOKENS : 0).withTag(trace == null ? null : trace.runId)).whenComplete((call, err) -> server.execute(() -> {
			if (!BuilderManager.endPlanning(jen, planning))
				return; // cancelled or undone while planning
			if (err != null) {
				Throwable cause = err.getCause() != null ? err.getCause() : err;
				ModelStatus.reportFailure(server, cause);
				if (trace != null)
					trace.callFailed(cause);
				BuilderManager.say(player, "I couldn't reach my model: " + LlmClient.truncate(String.valueOf(cause.getMessage()), 200));
				return;
			}
			ModelStatus.reportSuccess(server);
			if (trace != null)
				trace.call(call);
			JsonObject answer;
			try {
				JsonElement e = JsonParser.parseString(LlmClient.extractJson(call.text()));
				answer = e.isJsonObject() ? e.getAsJsonObject() : null;
			} catch (RuntimeException ex) {
				answer = null;
			}
			JsonObject spec = answer != null && answer.has("spec") && answer.get("spec").isJsonObject() ? answer.getAsJsonObject("spec") : null;
			if (spec == null) {
				route(trace, "edit_failed");
				BuilderManager.say(player, "Sorry, I couldn't work out that change. Try saying it another way.");
				return;
			}
			if (answer.has("reply") && answer.get("reply").isJsonPrimitive())
				BuilderManager.say(player, LlmClient.truncate(answer.get("reply").getAsString(), 300));
			applyEdit(player, built, spec, instruction, trace);
		}));
	}

	private static void applyEdit(ServerPlayer player, Built old, JsonObject spec, String instruction, @Nullable RunTrace trace) {
		JsonObject before = old.spec();
		if (spec.equals(before)) {
			route(trace, "edit_nothing");
			BuilderManager.say(player, "That's already how it is, so I left it as it is.");
			return;
		}
		boolean wasRedstone = old.route().equals("redstone");
		boolean isRedstone = str(spec, "kind").equals("redstone") || !str(spec, "logic").isEmpty();
		if (wasRedstone != isRedstone) {
			route(trace, "edit_refused");
			BuilderManager.say(player, "That would be a different kind of build. Say \"jen undo\" and ask me for it directly.");
			return;
		}
		if (isRedstone) {
			buildRedstone(player, spec, instruction, instruction, trace, Mode.REPLACE);
			return;
		}
		if (!VoxelGenerator.available()) {
			route(trace, "no_generator");
			BuilderManager.say(player, "My generator isn't installed anymore, so I can't change the building.");
			return;
		}
		if (old.route().equals("composed")) {
			if (!spec.has("layout") || !spec.get("layout").isJsonObject())
				spec.add("layout", before.get("layout").deepCopy()); // the model dropped it: keep the parts as they were
			boolean styleOnly = withoutStyle(spec).equals(withoutStyle(before));
			route(trace, styleOnly ? "edit_style" : "edit_parts");
			compose(player, spec, old.genText(), old.seed(), styleOnly ? Mode.OVERLAY : Mode.DIFF, trace, null);
			return;
		}
		// adding a new structure next to a single build (e.g. "add a fountain next to the pool", "add another tower beside it"): place it beside the old build instead of replacing it
		String oldKind = str(before, "kind"), newKind = str(spec, "kind");
		String specPlace = str(spec, "place");
		boolean wantsRel = !specPlace.isEmpty() && !specPlace.equals("here");
		String explicit = explicitPlace(instruction);
		if (isAddition(instruction) && (!newKind.equals(oldKind) || wantsRel || explicit != null)) {
			Placement placement = resolvePlacement(player, spec, instruction);
			if (placement == null) {
				JenEntity jen = BuilderManager.findOwnedJen(player);
				PlacedBuild last = jen == null ? null : BuilderManager.session(jen).lastBuild();
				if (last != null)
					placement = new Placement(last, wantsRel ? specPlace : explicit != null ? explicit : "next_to", attachWord(instruction) ? 0 : 2);
			}
			if (placement != null) {
				route(trace, "generator");
				long seed = GeneratedBuild.newSeed();
				String text = PlannerSpec.describe(spec);
				BuilderManager.buildComputed(player, text, GeneratedBuild.fromSpec(spec, text, seed),
						"Adding \"" + LlmClient.truncate(instruction, 60) + "\" " + describeRelation(placement.relation()) + " " + placement.target().name() + "...",
						new Built("generator", spec, seed, text), Mode.NEW, placement);
				return;
			}
		}
		if (withoutStyle(spec).equals(withoutStyle(before))) {
			// palette only: same seed and text give the same shape, so only blocks whose material changed are placed
			route(trace, "edit_style");
			BuilderManager.buildComputed(player, old.genText(), GeneratedBuild.fromSpec(spec, old.genText(), old.seed()), "Repainting it...",
					new Built("generator", spec, old.seed(), old.genText()), Mode.OVERLAY);
			return;
		}
		String text = old.genText() + "; " + instruction;
		route(trace, "edit_shape");
		BuilderManager.buildComputed(player, text, GeneratedBuild.fromSpec(spec, text, old.seed()), "Reworking it...", new Built("generator", spec, old.seed(), text),
				Mode.REPLACE);
	}

	// ------------------------------------------------------------------ relative placement

	private static final Pattern ATTACH_WORDS = Pattern.compile("\\b(attach|attached|connect|connected|touching|flush|against)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern ADD_WORDS = Pattern.compile("\\b(add|attach|put|place)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern REPLACE_WORDS = Pattern.compile("\\b(replace|turn it into|change it to|instead of|make it a)\\b", Pattern.CASE_INSENSITIVE);
	private static final Pattern TARGET_REF = Pattern.compile(
			"\\b(?:next to|beside|behind|in front of|left of|right of|north of|south of|east of|west of|on top of|above|by|near|onto|against|to)\\s+(?:the\\s+|my\\s+|that\\s+)?([a-z]+)",
			Pattern.CASE_INSENSITIVE);

	/** Resolves relative placement (next to / behind / on top of an earlier build) from the spec's "place" or the player's words, or null for "here". */
	private static @Nullable Placement resolvePlacement(ServerPlayer player, JsonObject spec, String said) {
		JenEntity jen = BuilderManager.findOwnedJen(player);
		if (jen == null)
			return null;
		BuilderManager.Session s = BuilderManager.session(jen);
		if (s.lastBuild() == null)
			return null;
		String place = str(spec, "place");
		if (place.isEmpty() || place.equals("here"))
			place = inferPlace(said);
		if (place == null || place.equals("here"))
			return null;
		String hint = targetHint(said);
		PlacedBuild target = s.findBuild(hint);
		if (target == null)
			return null;
		int gap = attachWord(said) ? 0 : 2;
		return new Placement(target, place, gap);
	}

	private static @Nullable String inferPlace(String said) {
		String p = explicitPlace(said);
		if (p != null)
			return p;
		if (Pattern.compile("\\b(add an?|add another)\\b", Pattern.CASE_INSENSITIVE).matcher(said).find())
			return "next_to";
		return null;
	}

	private static @Nullable String explicitPlace(String said) {
		String t = said.toLowerCase(Locale.ROOT);
		if (Pattern.compile("\\b(on top of|above it|above the|on the roof)\\b").matcher(t).find())
			return "on_top";
		if (Pattern.compile("\\b(behind it|behind the|in back of|at the back)\\b").matcher(t).find())
			return "behind";
		if (Pattern.compile("\\b(in front of it|in front of the|at the front)\\b").matcher(t).find())
			return "in_front";
		if (Pattern.compile("\\b(to the left|on the left|left of|left side)\\b").matcher(t).find())
			return "left";
		if (Pattern.compile("\\b(to the right|on the right|right of|right side)\\b").matcher(t).find())
			return "right";
		if (Pattern.compile("\\b(to the north|north of|north side)\\b").matcher(t).find())
			return "north";
		if (Pattern.compile("\\b(to the south|south of|south side)\\b").matcher(t).find())
			return "south";
		if (Pattern.compile("\\b(to the east|east of|east side)\\b").matcher(t).find())
			return "east";
		if (Pattern.compile("\\b(to the west|west of|west side)\\b").matcher(t).find())
			return "west";
		if (Pattern.compile("\\b(next to|beside|right by|near it|near the|attached to|attach|onto it|onto the|against it|against the)\\b")
				.matcher(t).find())
			return "next_to";
		return null;
	}

	private static @Nullable String targetHint(String said) {
		Matcher m = TARGET_REF.matcher(said);
		while (m.find()) {
			String w = m.group(1).toLowerCase(Locale.ROOT).replaceAll("s$", "");
			if (PlannerSpec.KINDS.contains(w))
				return w;
		}
		return null;
	}

	private static boolean attachWord(String text) {
		return ATTACH_WORDS.matcher(text).find();
	}

	private static boolean isAddition(String instruction) {
		return ADD_WORDS.matcher(instruction).find() && !REPLACE_WORDS.matcher(instruction).find();
	}

	private static String describeRelation(String relation) {
		return switch (relation) {
			case "in_front" -> "in front of";
			case "behind" -> "behind";
			case "left" -> "to the left of";
			case "right" -> "to the right of";
			case "north" -> "north of";
			case "south" -> "south of";
			case "east" -> "east of";
			case "west" -> "west of";
			case "on_top" -> "on top of";
			default -> "next to";
		};
	}

	// ------------------------------------------------------------------ helpers

	private static JsonObject withoutStyle(JsonObject spec) {
		JsonObject c = spec.deepCopy();
		c.remove("style");
		c.remove("place");
		return c;
	}

	private static @Nullable RunTrace trace(ServerPlayer player) {
		JenEntity jen = BuilderManager.findOwnedJen(player);
		return jen == null ? null : BuilderManager.session(jen).trace();
	}

	private static void route(@Nullable RunTrace trace, String route) {
		if (trace != null)
			trace.route(route);
	}

	private static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim().toLowerCase(Locale.ROOT) : "";
	}
}
