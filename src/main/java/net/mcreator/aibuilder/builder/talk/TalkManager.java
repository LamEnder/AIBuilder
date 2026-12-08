package net.mcreator.aibuilder.builder.talk;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.AABB;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.builder.llm.ContextWindow;
import net.mcreator.aibuilder.builder.llm.LlmClient;
import net.mcreator.aibuilder.builder.llm.LlmClient.Message;
import net.mcreator.aibuilder.entity.JenEntity;

import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Talking to Jen through the same OpenAI-compatible server used for building (LM Studio by default).
 * Each turn sends: the talk persona prompt (config/aibuilder/talk_prompt.md), the recent conversation,
 * and the player's message with a [Game state] block (time, weather, biome, Jen's activity, nearby things)
 * plus [Events] that happened since the last turn. Jen says the "reply" and carries out an optional "action".
 */
public final class TalkManager {
	public record Reply(String text, @Nullable String action, @Nullable String argument, @Nullable JsonObject spec) {
	}

	/** Events per Jen since the last talk turn (finished builds, failed tests...), sent once and then cleared. */
	private static final Map<UUID, List<String>> FEEDBACK = new ConcurrentHashMap<>();
	/** Recent conversation per Jen (user/assistant messages). */
	private static final Map<UUID, Deque<Message>> HISTORY = new ConcurrentHashMap<>();
	/** Jen ids with a talk call running, and that call's token (a late answer only releases its own call). */
	private static final Map<UUID, Object> IN_FLIGHT = new ConcurrentHashMap<>();

	private TalkManager() {
	}

	/** Records something that happened (build finished, test failed, unsupported action...) for the next turn's [Events]. */
	public static void note(@Nullable UUID jenId, String text) {
		if (jenId != null)
			FEEDBACK.computeIfAbsent(jenId, k -> new ArrayList<>()).add(text);
	}

	public static void clearAll() {
		FEEDBACK.clear();
		HISTORY.clear();
		IN_FLIGHT.clear();
	}

	public static void talk(ServerPlayer player, String message) {
		talk(player, message, false);
	}

	/**
	 * One planner/talk turn: one schema-constrained call returns Jen's reply, an action and (for builds) a spec, which
	 * {@link BuildRouter} turns into a build. {@code buildIntent}: the player used a build command (/aibuild &lt;text&gt;,
	 * "jen, build ..."), so the model is told to answer with action "build". During a benchmark run (the session has a
	 * trace) the turn is isolated: no chat history, no pending events, nothing remembered.
	 */
	public static void talk(ServerPlayer player, String message, boolean buildIntent) {
		JenEntity jen = BuilderManager.findOrSummonJen(player, () -> talk(player, message, buildIntent));
		if (jen == null)
			return;
		UUID jenId = jen.getUUID();
		if (net.mcreator.aibuilder.builder.llm.ModelStatus.fallbackActive()) {
			String t = AIBuilderConfig.get().chatTrigger;
			speak(jen, player, "I can't really talk without my model, and it's offline right now. Simple things still work: \"" + t + " follow\", \"" + t + " stay\", \""
					+ t + " come\", \"" + t + " stop\", \"" + t + " undo\", \"" + t + " status\".");
			return;
		}
		Object flight = new Object();
		if (IN_FLIGHT.putIfAbsent(jenId, flight) != null) {
			BuilderManager.say(player, "One second, I'm still thinking about what you said...");
			return;
		}
		// check busy BEFORE building [Game state], so the current call's PLANNING state doesn't tell the model Jen is already busy
		if (buildIntent && BuilderManager.isBusy(jen)) {
			IN_FLIGHT.remove(jenId, flight);
			BuilderManager.say(player, "I'm busy (" + BuilderManager.session(jen).state().name().toLowerCase(Locale.ROOT)
					+ "). Say \"" + AIBuilderConfig.get().chatTrigger + " stop\" or use /aibuild cancel first.");
			return;
		}
		net.mcreator.aibuilder.builder.bench.RunTrace trace = BuilderManager.session(jen).trace();
		boolean isolated = trace != null;
		if (isolated)
			FEEDBACK.remove(jenId); // events of earlier benchmark runs must not leak into this one
		Deque<Message> history = isolated ? new ArrayDeque<>() : HISTORY.computeIfAbsent(jenId, k -> new ArrayDeque<>());
		String said = buildIntent ? message + "\n(" + player.getName().getString() + " used the build command: answer with action \"build\" and a spec.)" : message;
		String userMsg = userMessage(player, jen, said); // consumes the pending events once, while state is still IDLE
		// remember where the player stood when they asked, and mark Jen busy (PLANNING) for the whole planner call
		BuilderManager.captureAnchor(jen, player);
		int plan = buildIntent ? BuilderManager.startPlanning(jen) : -1;
		MinecraftServer server = player.level().getServer();
		// hard guard: a prompt over 0.85 of the context is compacted first, then trimmed (it must never overflow)
		java.util.function.Supplier<List<Message>> build = () -> {
			List<Message> m = new ArrayList<>();
			m.add(Message.system(systemPrompt() + (isolated ? "" : TalkMemory.promptSection(jen))));
			m.addAll(history);
			m.add(Message.user(userMsg));
			return m;
		};
		int estimate = ContextWindow.estimate(build.get());
		if (!isolated && estimate > TalkMemory.hardLimit())
			TalkMemory.compact(server, jen, history, estimate, "guard").whenComplete((v, e) -> send(server, player, jen, message, history, build, trace, flight, plan));
		else
			send(server, player, jen, message, history, build, trace, flight, plan);
	}

	private static void send(MinecraftServer server, ServerPlayer player, JenEntity jen, String message, Deque<Message> history,
			java.util.function.Supplier<List<Message>> build, net.mcreator.aibuilder.builder.bench.@Nullable RunTrace trace, Object flight, int planning) {
		UUID jenId = jen.getUUID();
		boolean isolated = trace != null;
		AIBuilderConfig cfg = AIBuilderConfig.get();
		int dropped = TalkMemory.trimToFit(history, build);
		if (dropped > 0)
			AibuilderMod.LOGGER.info("[AIBuilder] talk memory: dropped the {} oldest turns so the prompt fits {} tokens", dropped, TalkMemory.hardLimit());
		List<Message> msgs = build.get();
		LlmClient.complete(msgs, LlmClient.Options.forTalking().withTag(trace == null ? null : trace.runId)).whenComplete((call, err) -> server.execute(() -> {
			IN_FLIGHT.remove(jenId, flight);
			// a build request that was cancelled or undone while the model was thinking: drop the answer
			if (planning >= 0 && !BuilderManager.endPlanning(jen, planning)) {
				AibuilderMod.LOGGER.info("[AIBuilder] dropped a planner answer: the request was cancelled while planning");
				return;
			}
			if (err != null) {
				Throwable cause = err.getCause() != null ? err.getCause() : err;
				net.mcreator.aibuilder.builder.llm.ModelStatus.reportFailure(server, cause);
				if (trace != null)
					trace.callFailed(cause);
				String why = String.valueOf(cause.getMessage());
				AibuilderMod.LOGGER.warn("[AIBuilder] talk request to {} failed: {}", cfg.baseUrl, why);
				player.sendSystemMessage(Component.literal("[AIBuilder] Jen can't talk right now (" + LlmClient.truncate(why, 160)
						+ "). Is the LM Studio server running at " + cfg.baseUrl + " with a model loaded?").withStyle(ChatFormatting.RED));
				return;
			}
			net.mcreator.aibuilder.builder.llm.ModelStatus.reportSuccess(server);
			Reply reply = parseReply(call.text());
			if (trace != null) {
				trace.call(call);
				trace.planner(formatValid(call.text()), reply.action() == null ? "none" : reply.action(), reply.spec());
			}
			if (!isolated) {
				// remember the turn (only the player's words, not the bulky game state)
				history.addLast(Message.user(message));
				JsonObject answer = new JsonObject();
				answer.addProperty("reply", reply.text());
				answer.addProperty("action", reply.action() == null ? "none" : reply.action());
				history.addLast(Message.assistant(answer.toString()));
				TalkMemory.recordPromptTokens(jenId, call.tokensIn(), msgs);
				if (TalkMemory.wantsCompaction(jenId, history))
					TalkMemory.compact(server, jen, history, Math.max(call.tokensIn(), ContextWindow.estimate(build.get())), "after turn");
				// if compaction keeps failing, don't let the history grow without bound
				while (history.size() > 4 * Math.max(TalkMemory.KEEP_ALWAYS, cfg.talkKeepTurns) && !TalkMemory.compacting(jenId))
					history.removeFirst();
			}
			JenEntity now = BuilderManager.findOwnedJen(player);
			// a vague build gets a question first; the planner's reply already promises the build, so it is not spoken
			boolean asking = "build".equals(reply.action()) && Clarify.wouldAsk(player, reply.spec(), message, trace != null);
			if (!asking)
				speak(now != null ? now : jen, player, reply.text());
			if (reply.action() != null)
				perform(player, jenId, reply, message, trace != null);
			else if (trace != null)
				trace.route("no_build");
		}));
	}

	/** Lets Jen take a new talk turn although an older call is still running (that request was cancelled). */
	public static void releaseFlight(UUID jenId) {
		IN_FLIGHT.remove(jenId);
	}

	/** Forgets the word-for-word conversation of this Jen (the memory note is cleared separately). */
	public static void clearHistory(UUID jenId) {
		HISTORY.remove(jenId);
	}

	// ------------------------------------------------------------------ request

	/** The player's words plus the current game state and recent events (unless switch S4, talkGameState, is off). */
	static String userMessage(ServerPlayer player, JenEntity jen, String message) {
		return userMessage(player, jen, message, true);
	}

	/** {@code consumeEvents}: false leaves the pending [Events] in place (benchmark calls must not eat them). */
	static String userMessage(ServerPlayer player, JenEntity jen, String message, boolean consumeEvents) {
		StringBuilder sb = new StringBuilder();
		sb.append(player.getName().getString()).append(" says: ").append(message);
		List<String> fb = consumeEvents ? FEEDBACK.remove(jen.getUUID()) : FEEDBACK.get(jen.getUUID());
		if (!AIBuilderConfig.get().talkGameState)
			return sb.toString();
		sb.append("\n\n[Game state]\n").append(context(player, jen));
		List<String> t = targets(player, jen);
		if (t.size() > 1)
			sb.append("\nNearby / known: ").append(String.join(", ", t.subList(1, t.size())));
		if (fb != null && !fb.isEmpty())
			sb.append("\n[Events since last message]\n- ").append(String.join("\n- ", fb));
		return sb.toString();
	}

	// ------------------------------------------------------------------ research: output constraint (S5) and evaluation

	/** Jen's eight talk actions, in the order of the talk prompt. */
	public static final List<String> ACTIONS = List.of("none", "follow", "stay", "come", "stop", "undo", "build", "edit");

	/** The talk/planner system prompt: talk_prompt.md plus the spec instructions and the names of the saved designs. */
	public static String systemPrompt() {
		return AIBuilderConfig.talkPrompt() + PlannerSpec.promptSection();
	}

	/**
	 * JSON schema of every talk/planner reply: {"reply": string, "action": one of {@link #ACTIONS}, "prompt": string, "spec": spec}.
	 * "spec" is optional, so replies that are not builds stay short.
	 */
	public static JsonObject replySchema() {
		boolean withSpec = true;
		JsonObject str = new JsonObject();
		str.addProperty("type", "string");
		JsonObject action = new JsonObject();
		action.addProperty("type", "string");
		JsonArray values = new JsonArray();
		ACTIONS.forEach(values::add);
		action.add("enum", values);
		JsonObject props = new JsonObject();
		props.add("reply", str);
		props.add("action", action);
		props.add("prompt", str.deepCopy());
		if (withSpec)
			props.add("spec", PlannerSpec.schema());
		JsonArray required = new JsonArray();
		required.add("reply");
		required.add("action");
		required.add("prompt");
		JsonObject schema = new JsonObject();
		schema.addProperty("type", "object");
		schema.add("properties", props);
		schema.add("required", required);
		schema.addProperty("additionalProperties", false);
		return schema;
	}

	/**
	 * Strict format check for the command experiments: the answer contains a JSON object with a string "reply"
	 * and an "action" that is exactly one of Jen's eight actions. (Jen herself parses more leniently.)
	 */
	public static boolean formatValid(String raw) {
		JsonObject o = asObject(raw);
		if (o == null || !o.has("reply") || !o.get("reply").isJsonPrimitive() || !o.has("action") || !o.get("action").isJsonPrimitive())
			return false;
		return ACTIONS.contains(o.get("action").getAsString());
	}

	/**
	 * One benchmark turn: what Jen would answer to {@code utterance} right now, without speaking, acting,
	 * touching her chat history or consuming pending events. Each call starts with an empty history.
	 * {@code actionPred} is the reply's action if the format is valid, otherwise "none" (proposal 3.3.7).
	 */
	public record Evaluation(LlmClient.Completion call, Reply reply, boolean formatValid, String actionPred, String actionLenient) {
	}

	public static java.util.concurrent.CompletableFuture<Evaluation> evaluate(ServerPlayer player, JenEntity jen, String utterance, @Nullable String tag) {
		List<Message> msgs = List.of(Message.system(systemPrompt()), Message.user(userMessage(player, jen, utterance, false)));
		return LlmClient.complete(msgs, LlmClient.Options.forTalking().withTag(tag)).thenApply(c -> {
			Reply r = parseReply(c.text());
			boolean valid = formatValid(c.text());
			String lenient = r.action() == null ? "none" : r.action();
			String pred = valid ? asObject(c.text()).get("action").getAsString() : "none";
			return new Evaluation(c, r, valid, pred, lenient);
		});
	}


	/** "player" first, then the last build's name and the kinds of creatures near Jen. */
	static List<String> targets(ServerPlayer player, JenEntity jen) {
		Set<String> t = new LinkedHashSet<>();
		t.add("player");
		String build = BuilderManager.lastBuildName(jen);
		if (build != null)
			t.add(build);
		for (Entity e : jen.level().getEntities(jen, new AABB(jen.blockPosition()).inflate(16), e -> e.isAlive() && !(e instanceof ServerPlayer))) {
			if (t.size() >= 10)
				break;
			t.add(EntityType.getKey(e.getType()).getPath());
		}
		return new ArrayList<>(t);
	}

	/** Short plain-English description of the situation, e.g. "Daytime. Clear weather. Biome: plains. Jen is idle..." */
	static String context(ServerPlayer player, JenEntity jen) {
		ServerLevel level = player.level();
		StringBuilder sb = new StringBuilder();
		long time = level.getDefaultClockTime() % 24000L;
		sb.append(time < 12000 ? "Daytime" : time < 13800 ? "Sunset" : time < 22300 ? "Night" : "Sunrise").append(". ");
		sb.append(level.isThundering() ? "Thunderstorm" : level.isRaining() ? "Raining" : "Clear weather").append(". ");
		level.getBiome(player.blockPosition()).unwrapKey().ifPresent(k -> sb.append("Biome: ").append(k.identifier().getPath().replace('_', ' ')).append(". "));
		String dim = level.dimension().identifier().getPath();
		if (!dim.equals("overworld"))
			sb.append("Dimension: ").append(dim.replace('_', ' ')).append(". ");
		sb.append("Player ").append(player.getName().getString()).append(" has ").append(Math.round(player.getHealth())).append(" health. ");
		sb.append("Jen is ").append(BuilderManager.describeActivity(jen)).append(", ").append(Math.round(jen.distanceTo(player))).append(" blocks from the player. ");
		String build = BuilderManager.describeLastBuild(jen, player.blockPosition());
		if (build != null)
			sb.append("Last build: ").append(build).append(". ");
		long hostiles = level.getEntities(jen, new AABB(player.blockPosition()).inflate(16), e -> e.isAlive() && e.getType().getCategory() == net.minecraft.world.entity.MobCategory.MONSTER).size();
		if (hostiles > 0)
			sb.append(hostiles).append(" hostile mob(s) nearby.");
		return sb.toString().trim();
	}

	// ------------------------------------------------------------------ response

	/**
	 * Accepts many reply shapes: plain text; {"reply"|"say"|"text"|"response"|"content"|"message": "..."};
	 * Ollama /api/chat {"message":{"content":...}}; OpenAI {"choices":[{"message":{"content":...}}]};
	 * and any of those whose text is itself a JSON object (format=schema). Optional "action" + "target"/"argument"/"prompt".
	 */
	public static Reply parseReply(String raw) {
		JsonObject o = asObject(raw);
		if (o == null)
			return new Reply(clean(raw), null, null, null);
		// unwrap transport envelopes
		for (int depth = 0; depth < 3; depth++) {
			JsonObject inner = null;
			if (o.has("choices") && o.get("choices").isJsonArray() && !o.getAsJsonArray("choices").isEmpty())
				inner = obj(o.getAsJsonArray("choices").get(0).getAsJsonObject().get("message"));
			else if (o.has("message") && o.get("message").isJsonObject())
				inner = o.getAsJsonObject("message");
			if (inner != null && inner.has("content") && inner.get("content").isJsonPrimitive()) {
				String content = inner.get("content").getAsString();
				JsonObject parsed = asObject(content);
				if (parsed == null)
					return new Reply(clean(content), null, null, null);
				o = parsed;
				continue;
			}
			for (String k : new String[]{"response", "output", "result"}) {
				if (o.has(k) && o.get(k).isJsonPrimitive()) {
					JsonObject parsed = asObject(o.get(k).getAsString());
					if (parsed != null) {
						o = parsed;
						inner = o;
					}
				}
			}
			if (inner == null)
				break;
		}
		String text = firstString(o, "reply", "say", "speech", "text", "response", "answer", "content", "message", "output");
		String action = firstString(o, "action", "command", "intent");
		String arg = firstString(o, "argument", "prompt", "target", "build", "args");
		if (arg == null && o.has("targets") && o.get("targets").isJsonArray() && !o.getAsJsonArray("targets").isEmpty())
			arg = o.getAsJsonArray("targets").get(0).getAsString();
		if (text == null)
			text = action != null ? "Okay." : clean(raw);
		return new Reply(clean(text), action == null || action.isBlank() || action.equalsIgnoreCase("none") ? null : action.toLowerCase(Locale.ROOT).trim(), arg,
				PlannerSpec.specOf(o));
	}

	/** {@code message}: the player's own words (the build text when the reply has no one-line "prompt"). */
	private static void perform(ServerPlayer player, UUID jenId, Reply r, String message, boolean benchmark) {
		String a = r.action();
		String arg = r.argument() == null ? "" : r.argument().trim();
		switch (a) {
			case "follow", "follow_player" -> BuilderManager.setFollow(player, true);
			case "stay", "wait", "stop_following" -> BuilderManager.setFollow(player, false);
			case "come", "come_here" -> BuilderManager.callJen(player, () -> BuilderManager.setFollow(player, true));
			case "goto", "go_to", "move_to", "go" -> {
				if (arg.isEmpty() || arg.equalsIgnoreCase("player"))
					BuilderManager.callJen(player, () -> BuilderManager.setFollow(player, true));
				else
					note(jenId, "Action " + a + " to '" + arg + "' is not supported yet; only the player can be a go-to target.");
			}
			case "stop", "cancel" -> BuilderManager.cancel(player);
			case "undo" -> BuilderManager.undo(player);
			case "build" -> {
				if (r.spec() != null)
					AibuilderMod.LOGGER.info("[AIBuilder] talk spec: {}", r.spec());
				if (arg.isEmpty() || arg.equalsIgnoreCase("player"))
					arg = r.spec() != null ? PlannerSpec.describe(r.spec()) : message;
				if (!Clarify.intercept(player, r.spec(), arg, message, benchmark))
					BuildRouter.build(player, r.spec(), arg, message);
			}
			case "edit", "change" -> BuildRouter.edit(player, arg.isEmpty() ? message : arg);
			default -> note(jenId, "Action '" + a + "' is not supported. Supported: follow, stay, come, goto(player), stop, undo, build, edit.");
		}
	}

	/** Jen's reply goes to the speaker and to everyone within hearing range of Jen. */
	static void speak(JenEntity jen, ServerPlayer speaker, String text) {
		if (text == null || text.isBlank())
			return;
		int r = AIBuilderConfig.get().talkHearingRadius;
		Set<ServerPlayer> hearers = new LinkedHashSet<>();
		hearers.add(speaker);
		if (jen.level() instanceof ServerLevel level)
			for (ServerPlayer p : level.players())
				if (p.distanceToSqr(jen) <= (double) r * r)
					hearers.add(p);
		for (ServerPlayer p : hearers)
			BuilderManager.say(p, text);
	}

	// ------------------------------------------------------------------ helpers

	private static @Nullable JsonObject asObject(String s) {
		if (s == null)
			return null;
		String t = s.replaceAll("(?s)<think>.*?</think>", "").trim();
		int a = t.indexOf('{'), b = t.lastIndexOf('}');
		if (a < 0 || b <= a)
			return null;
		try {
			JsonElement e = JsonParser.parseString(t.substring(a, b + 1));
			return e.isJsonObject() ? e.getAsJsonObject() : null;
		} catch (Exception ex) {
			return null;
		}
	}

	private static @Nullable JsonObject obj(@Nullable JsonElement e) {
		return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
	}

	private static @Nullable String firstString(JsonObject o, String... keys) {
		for (String k : keys)
			if (o.has(k) && o.get(k).isJsonPrimitive() && !o.get(k).getAsString().isBlank())
				return o.get(k).getAsString();
		return null;
	}

	private static String clean(String s) {
		String t = s == null ? "" : s.replaceAll("(?s)<think>.*?</think>", "").replaceAll("```[a-z]*", "").trim();
		if (t.length() > 2 && t.startsWith("\"") && t.endsWith("\""))
			t = t.substring(1, t.length() - 1);
		return LlmClient.truncate(t, 600);
	}

}
