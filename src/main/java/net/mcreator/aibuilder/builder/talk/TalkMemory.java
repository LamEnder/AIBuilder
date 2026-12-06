package net.mcreator.aibuilder.builder.talk;

import com.mojang.serialization.Codec;

import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.registries.NeoForgeRegistries;
import net.neoforged.neoforge.registries.RegisterEvent;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.llm.ContextWindow;
import net.mcreator.aibuilder.builder.llm.LlmClient;
import net.mcreator.aibuilder.builder.llm.LlmClient.Message;
import net.mcreator.aibuilder.entity.JenEntity;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Jen's long-term talk memory (task B, 6 Dec 2026), so she can serve players for long sessions without overflowing the
 * model's context. Per Jen the talk prompt is: persona + a rolling memory note + the last turns word for word. When a
 * call's prompt passes {@code compactAt} of the context, or more than {@code talkKeepTurns} turns pile up, the oldest
 * turns (never the last {@link #KEEP_ALWAYS}) are folded into the note by one short call without a schema. The note is
 * stored on Jen (a data attachment), so it survives restarts.
 */
@EventBusSubscriber
public final class TalkMemory {
	/** The last turns are never summarized. */
	public static final int KEEP_ALWAYS = 4;
	/** Hard guard: a prompt may use at most this share of the context (the rest is for the answer). */
	public static final double HARD_LIMIT = 0.85;
	private static final int SUMMARY_TOKENS = 200;
	private static final int NOTE_MAX_CHARS = 1500;

	public static final AttachmentType<String> MEMORY = AttachmentType.builder(() -> "").serialize(Codec.STRING.fieldOf("note"), s -> !s.isEmpty()).build();

	/** prompt_tokens of the last talk call per Jen (as reported by the server, else estimated). */
	private static final Map<UUID, Integer> LAST_PROMPT = new ConcurrentHashMap<>();
	private static final Set<UUID> COMPACTING = ConcurrentHashMap.newKeySet();

	private static final String SUMMARY_PROMPT = """
			You keep the memory of Jen, a Minecraft builder NPC who talks with players. Merge the old memory and the conversation
			below into one short note of plain sentences (at most 120 words, no JSON, no lists of every message). Keep what still
			matters later: who the players are and what they call things, what was built where, open requests and promises,
			preferences (materials, styles, sizes). Refer to players by name, not he or she. Drop small talk, the weather and
			anything that is done and no longer matters.""";

	private TalkMemory() {
	}

	@SubscribeEvent
	public static void register(RegisterEvent event) {
		event.register(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, Identifier.fromNamespaceAndPath(AibuilderMod.MODID, "talk_memory"), () -> MEMORY);
	}

	// ------------------------------------------------------------------ the note

	public static String note(JenEntity jen) {
		return jen.getData(MEMORY);
	}

	public static void clear(JenEntity jen) {
		jen.removeData(MEMORY);
		LAST_PROMPT.remove(jen.getUUID());
	}

	/** The memory part of the system prompt ("" when there is none). */
	public static String promptSection(JenEntity jen) {
		String n = note(jen);
		return n.isBlank() ? "" : "\n\n[Memory of earlier conversation]\n" + n;
	}

	// ------------------------------------------------------------------ budget

	/** Most prompt tokens a call may use: 0.85 of the context, and always room for the answer (talkMaxTokens). */
	public static int hardLimit() {
		int ctx = ContextWindow.tokens();
		return Math.max(256, Math.min((int) (ctx * HARD_LIMIT), ctx - Math.max(64, AIBuilderConfig.get().talkMaxTokens)));
	}

	public static void recordPromptTokens(UUID jenId, int reported, List<Message> sent) {
		LAST_PROMPT.put(jenId, reported > 0 ? reported : ContextWindow.estimate(sent));
	}

	/** After a turn: the last prompt passed compactAt of the context, or more turns than talkKeepTurns are kept. */
	public static boolean wantsCompaction(UUID jenId, Deque<Message> history) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		int turns = history.size() / 2;
		if (turns <= KEEP_ALWAYS)
			return false;
		int last = LAST_PROMPT.getOrDefault(jenId, 0);
		return turns > Math.max(KEEP_ALWAYS, cfg.talkKeepTurns) || last > cfg.compactAt * ContextWindow.tokens();
	}

	/** Drops the oldest turns until the prompt fits the hard limit. Returns how many turns were dropped. */
	public static int trimToFit(Deque<Message> history, java.util.function.Supplier<List<Message>> build) {
		int dropped = 0;
		while (!history.isEmpty() && ContextWindow.estimate(build.get()) > hardLimit()) {
			history.removeFirst();
			if (!history.isEmpty() && history.peekFirst().role().equals("assistant"))
				history.removeFirst();
			dropped++;
		}
		return dropped;
	}

	// ------------------------------------------------------------------ compaction

	/**
	 * Folds all but the last {@link #KEEP_ALWAYS} turns into the memory note with one short call. Completes (on the server
	 * thread) when done or failed; does nothing if a compaction for this Jen is already running. {@code promptBefore}: the
	 * size of the conversation prompt before, for the log.
	 */
	public static CompletableFuture<Void> compact(MinecraftServer server, JenEntity jen, Deque<Message> history, int promptBefore, String why) {
		UUID id = jen.getUUID();
		int fold = history.size() - 2 * KEEP_ALWAYS;
		if (fold < 2 || !COMPACTING.add(id))
			return CompletableFuture.completedFuture(null);
		List<Message> folded = new ArrayList<>(history).subList(0, fold - fold % 2);
		String oldNote = note(jen);
		StringBuilder convo = new StringBuilder();
		for (Message m : folded)
			convo.append(m.role().equals("user") ? "Player: " : "Jen: ").append(m.content()).append('\n');
		// the summary call itself must fit too: keep the newest part of what is folded
		int room = (int) ((hardLimit() - ContextWindow.estimate(List.of(Message.system(SUMMARY_PROMPT))) - oldNote.length() / 3.5) * 3.5) - 200;
		String text = convo.length() > room && room > 0 ? "..." + convo.substring(convo.length() - room) : convo.toString();
		List<Message> msgs = List.of(Message.system(SUMMARY_PROMPT),
				Message.user("Old memory:\n" + (oldNote.isBlank() ? "(none)" : oldNote) + "\n\nConversation to fold in:\n" + text));
		LlmClient.Options base = LlmClient.Options.of("compact", null);
		LlmClient.Options opt = new LlmClient.Options(base.model(), 0.3, SUMMARY_TOKENS, null, "compact", "before=" + promptBefore);
		CompletableFuture<Void> done = new CompletableFuture<>();
		LlmClient.complete(msgs, opt).whenComplete((call, err) -> server.execute(() -> {
			try {
				if (err != null) {
					AibuilderMod.LOGGER.warn("[AIBuilder] talk memory: compaction ({}) failed: {}", why, String.valueOf((err.getCause() != null ? err.getCause() : err).getMessage()));
					return;
				}
				String summary = clean(call.text());
				if (summary.isBlank()) {
					AibuilderMod.LOGGER.warn("[AIBuilder] talk memory: compaction ({}) returned no text", why);
					return;
				}
				if (!jen.isAlive() && jen.isRemoved())
					return;
				jen.setData(MEMORY, summary);
				int removed = 0;
				for (Message m : folded)
					if (!history.isEmpty() && history.peekFirst() == m) {
						history.removeFirst();
						removed++;
					}
				int after = ContextWindow.estimate(List.of(Message.system(TalkManager.systemPrompt() + promptSection(jen))))
						+ ContextWindow.estimate(new ArrayList<>(history));
				LAST_PROMPT.put(id, after);
				AibuilderMod.LOGGER.info("[AIBuilder] talk memory: folded {} turns into the note ({}): prompt ~{} -> ~{} tokens of {}", removed / 2, why, promptBefore, after,
						ContextWindow.tokens());
				LlmClient.logCompaction(call.model(), promptBefore, after, removed / 2);
			} finally {
				COMPACTING.remove(id);
				done.complete(null);
			}
		}));
		return done;
	}

	public static boolean compacting(UUID jenId) {
		return COMPACTING.contains(jenId);
	}

	private static String clean(String raw) {
		String s = raw == null ? "" : raw.replaceAll("(?s)<think>.*?</think>", "").trim();
		if (s.startsWith("```"))
			s = s.replaceAll("^```[a-zA-Z]*\\s*", "").replaceAll("```\\s*$", "").trim();
		return s.length() > NOTE_MAX_CHARS ? s.substring(0, NOTE_MAX_CHARS) : s;
	}
}
