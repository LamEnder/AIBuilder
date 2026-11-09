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
	public record Reply(String text, @Nullable String action, @Nullable String argument) {
	}

	/** Events per Jen since the last talk turn (finished builds, failed tests...), sent once and then cleared. */
	private static final Map<UUID, List<String>> FEEDBACK = new ConcurrentHashMap<>();
	/** Recent conversation per Jen (user/assistant messages). */
	private static final Map<UUID, Deque<Message>> HISTORY = new ConcurrentHashMap<>();
	private static final Set<UUID> IN_FLIGHT = ConcurrentHashMap.newKeySet();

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
		JenEntity jen = BuilderManager.findOrSummonJen(player, () -> talk(player, message));
		if (jen == null)
			return;
		UUID jenId = jen.getUUID();
		if (!IN_FLIGHT.add(jenId)) {
			BuilderManager.say(player, "One second, I'm still thinking about what you said...");
			return;
		}
		AIBuilderConfig cfg = AIBuilderConfig.get();
		Deque<Message> history = HISTORY.computeIfAbsent(jenId, k -> new ArrayDeque<>());
		Message userTurn = Message.user(userMessage(player, jen, message));
		List<Message> msgs = new ArrayList<>();
		msgs.add(Message.system(AIBuilderConfig.talkPrompt()));
		msgs.addAll(history);
		msgs.add(userTurn);

		MinecraftServer server = player.level().getServer();
		LlmClient.chat(msgs, LlmClient.Options.forTalking()).whenComplete((answer, err) -> server.execute(() -> {
			IN_FLIGHT.remove(jenId);
			if (err != null) {
				Throwable cause = err.getCause() != null ? err.getCause() : err;
				String why = String.valueOf(cause.getMessage());
				AibuilderMod.LOGGER.warn("[AIBuilder] talk request to {} failed: {}", cfg.baseUrl, why);
				player.sendSystemMessage(Component.literal("[AIBuilder] Jen can't talk right now (" + LlmClient.truncate(why, 160)
						+ "). Is the LM Studio server running at " + cfg.baseUrl + " with a model loaded?").withStyle(ChatFormatting.RED));
				return;
			}
			Reply reply = parseReply(answer);
			// remember the turn (only the player's words, not the bulky game state)
			history.addLast(Message.user(message));
			JsonObject said = new JsonObject();
			said.addProperty("reply", reply.text());
			said.addProperty("action", reply.action() == null ? "none" : reply.action());
			history.addLast(Message.assistant(said.toString()));
			while (history.size() > Math.max(0, cfg.talkHistory))
				history.removeFirst();
			JenEntity now = BuilderManager.findOwnedJen(player);
			speak(now != null ? now : jen, player, reply.text());
			if (reply.action() != null)
				perform(player, jenId, reply);
		}));
	}

	// ------------------------------------------------------------------ request

	/** The player's words plus the current game state and recent events. */
	static String userMessage(ServerPlayer player, JenEntity jen, String message) {
		StringBuilder sb = new StringBuilder();
		sb.append(player.getName().getString()).append(" says: ").append(message).append("\n\n[Game state]\n").append(context(player, jen));
		List<String> t = targets(player, jen);
		if (t.size() > 1)
			sb.append("\nNearby / known: ").append(String.join(", ", t.subList(1, t.size())));
		List<String> fb = FEEDBACK.remove(jen.getUUID());
		if (fb != null && !fb.isEmpty())
			sb.append("\n[Events since last message]\n- ").append(String.join("\n- ", fb));
		return sb.toString();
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
		String build = BuilderManager.lastBuildName(jen);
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
			return new Reply(clean(raw), null, null);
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
					return new Reply(clean(content), null, null);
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
		return new Reply(clean(text), action == null || action.isBlank() || action.equalsIgnoreCase("none") ? null : action.toLowerCase(Locale.ROOT).trim(), arg);
	}

	private static void perform(ServerPlayer player, UUID jenId, Reply r) {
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
				if (arg.isEmpty() || arg.equalsIgnoreCase("player"))
					note(jenId, "Action build needs a description in \"prompt\".");
				else
					BuilderManager.requestBuild(player, arg);
			}
			case "edit", "change" -> {
				if (!arg.isEmpty())
					BuilderManager.requestEdit(player, arg);
			}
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
