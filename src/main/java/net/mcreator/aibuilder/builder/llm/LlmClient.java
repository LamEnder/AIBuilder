package net.mcreator.aibuilder.builder.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;

import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Minimal async client for OpenAI-compatible /chat/completions endpoints. Never call .join() on the server thread. */
public final class LlmClient {
	public record Message(String role, String content) {
		public static Message system(String c) {
			return new Message("system", c);
		}

		public static Message user(String c) {
			return new Message("user", c);
		}

		public static Message assistant(String c) {
			return new Message("assistant", c);
		}
	}

	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).version(HttpClient.Version.HTTP_1_1).build();

	private LlmClient() {
	}

	/**
	 * Per-request settings. Every call goes to the one planner/talk model (talkModel, else model) with the talk settings.
	 * {@code jsonSchema}: if set, sent as response_format json_schema. {@code kind}: "talk" (the planner turn), "spec_edit",
	 * "compact"... for the call log. {@code tag}: optional run id, added to the log file names.
	 */
	public record Options(String model, double temperature, int maxTokens, @Nullable JsonObject jsonSchema, String kind, @Nullable String tag) {
		/** The planner/talk turn: always schema-constrained (reply, action, prompt, spec). */
		public static Options forTalking() {
			return of("talk", net.mcreator.aibuilder.builder.talk.TalkManager.replySchema());
		}

		/** Another call to the same model, e.g. kind "spec_edit" with the spec-edit schema. */
		public static Options of(String kind, @Nullable JsonObject schema) {
			AIBuilderConfig c = AIBuilderConfig.get();
			return new Options(c.talkModel == null || c.talkModel.isBlank() ? c.model : c.talkModel, c.talkTemperature, c.talkMaxTokens, schema, kind, null);
		}

		public Options withTag(@Nullable String t) {
			return new Options(model, temperature, maxTokens, jsonSchema, kind, t);
		}

		/** At least {@code min} answer tokens (layouts list many parts and run past talkMaxTokens). */
		public Options withMinTokens(int min) {
			return maxTokens <= 0 || maxTokens >= min ? this : new Options(model, temperature, min, jsonSchema, kind, tag);
		}
	}

	/**
	 * One finished model call. Tokens are -1 when the server does not report usage; seed is -1 when none was sent.
	 * Latency is measured from sending the chat request to receiving the full answer.
	 */
	public record Completion(String text, String model, long latencyMs, int tokensIn, int tokensOut, @Nullable String finishReason, long seed, @Nullable String logFile) {
		/** The server stopped because it hit max_tokens / the context limit, so the answer is probably cut off. */
		public boolean truncated() {
			return "length".equals(finishReason);
		}
	}

	public static CompletableFuture<String> chat(List<Message> messages, Options opt) {
		return complete(messages, opt).thenApply(Completion::text);
	}

	/** Like {@link #chat} but also returns the call's model, latency and token usage. */
	public static CompletableFuture<Completion> complete(List<Message> messages, Options opt) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		String base = cfg.baseUrl.replaceAll("/+$", "");
		CompletableFuture<String> model = opt.model() == null || opt.model().isBlank() ? loadedModel(base) : CompletableFuture.completedFuture(opt.model());
		return model.thenCompose(m -> send(messages, opt, m, base));
	}

	private static volatile String cachedModel;
	private static volatile String cachedFor;

	/** Asks the server which models it has (GET /models, LM Studio lists the loaded ones) and uses the first. */
	public static CompletableFuture<String> loadedModel(String base) {
		if (cachedModel != null && base.equals(cachedFor))
			return CompletableFuture.completedFuture(cachedModel);
		HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base + "/models")).timeout(Duration.ofSeconds(15)).GET();
		authorize(req);
		return HTTP.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).thenApply(resp -> {
			if (resp.statusCode() / 100 != 2)
				throw new LlmException("HTTP " + resp.statusCode() + " from " + base + "/models: " + truncate(resp.body(), 200));
			JsonArray data = JsonParser.parseString(resp.body()).getAsJsonObject().getAsJsonArray("data");
			for (JsonElement e : data) {
				String id = e.getAsJsonObject().get("id").getAsString();
				if (id.toLowerCase().contains("embed"))
					continue; // skip embedding models
				cachedModel = id;
				cachedFor = base;
				AibuilderMod.LOGGER.info("[AIBuilder] Using model '{}' from {}", id, base);
				return id;
			}
			throw new LlmException("No model is loaded on " + base + ". Load a model in LM Studio (or set \"model\" in config/aibuilder/aibuilder.json).");
		});
	}

	public static void clearModelCache() {
		cachedModel = null;
	}

	private static void authorize(HttpRequest.Builder req) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		if (cfg.apiKey != null && !cfg.apiKey.isBlank())
			req.header("Authorization", "Bearer " + cfg.apiKey.trim());
		for (Map.Entry<String, String> h : cfg.extraHeaders.entrySet())
			req.header(h.getKey(), h.getValue());
	}

	private static CompletableFuture<Completion> send(List<Message> messages, Options opt, String model, String base) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		long seed = cfg.seed;
		JsonObject body = new JsonObject();
		body.addProperty("model", model);
		body.addProperty("temperature", opt.temperature());
		if (opt.maxTokens() > 0)
			body.addProperty("max_tokens", opt.maxTokens());
		body.addProperty("stream", false);
		if (seed >= 0)
			body.addProperty("seed", seed);
		String effort = cfg.talkReasoningEffort; // "" or "default": not sent, the server decides
		if (effort != null && !effort.isBlank() && !effort.trim().equalsIgnoreCase("default"))
			body.addProperty("reasoning_effort", effort.trim());
		if (opt.jsonSchema() != null) {
			JsonObject schema = new JsonObject();
			schema.addProperty("name", "jen_reply");
			schema.addProperty("strict", true);
			schema.add("schema", opt.jsonSchema());
			JsonObject fmt = new JsonObject();
			fmt.addProperty("type", "json_schema");
			fmt.add("json_schema", schema);
			body.add("response_format", fmt);
		}
		JsonArray msgs = new JsonArray();
		for (Message m : messages) {
			JsonObject o = new JsonObject();
			o.addProperty("role", m.role());
			o.addProperty("content", m.content());
			msgs.add(o);
		}
		body.add("messages", msgs);

		String url = base + "/chat/completions";
		HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(Math.max(10, cfg.timeoutSeconds))).header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
		authorize(req);

		final List<Message> logged = new ArrayList<>(messages);
		final long start = System.nanoTime();
		CompletableFuture<Completion> result = HTTP.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).thenApply(resp -> {
			long latencyMs = (System.nanoTime() - start) / 1_000_000L;
			if (resp.statusCode() / 100 != 2)
				throw new LlmException("HTTP " + resp.statusCode() + " from " + url + ": " + truncate(resp.body(), 400));
			JsonObject json = JsonParser.parseString(resp.body()).getAsJsonObject();
			JsonArray choices = json.getAsJsonArray("choices");
			if (choices == null || choices.isEmpty())
				throw new LlmException("No choices in response: " + truncate(resp.body(), 400));
			JsonObject choice = choices.get(0).getAsJsonObject();
			String finish = choice.has("finish_reason") && choice.get("finish_reason").isJsonPrimitive() ? choice.get("finish_reason").getAsString() : null;
			String reported = json.has("model") && json.get("model").isJsonPrimitive() ? json.get("model").getAsString() : model;
			int tokensIn = -1, tokensOut = -1;
			if (json.has("usage") && json.get("usage").isJsonObject()) {
				JsonObject u = json.getAsJsonObject("usage");
				tokensIn = intOr(u, "prompt_tokens", -1);
				tokensOut = intOr(u, "completion_tokens", -1);
			}
			JsonObject msg = choice.getAsJsonObject("message");
			JsonElement content = msg == null ? null : msg.get("content");
			if (content == null || content.isJsonNull())
				throw new EmptyAnswerException("Empty message content (is maxTokens too small for a reasoning model?)", latencyMs, reported, tokensIn, tokensOut, finish);
			String text = content.getAsString();
			String file = log(logged, text, opt, reported, latencyMs, tokensIn, tokensOut, finish, seed);
			Completion c = new Completion(text, reported, latencyMs, tokensIn, tokensOut, finish, seed, file);
			logCall(opt, model, c, "ok", "");
			return c;
		});
		return result.whenComplete((c, err) -> {
			if (err == null)
				return;
			Throwable cause = err instanceof java.util.concurrent.CompletionException && err.getCause() != null ? err.getCause() : err;
			long latencyMs = cause instanceof EmptyAnswerException e ? e.latencyMs : (System.nanoTime() - start) / 1_000_000L;
			String reported = cause instanceof EmptyAnswerException e ? e.model : model;
			int in = cause instanceof EmptyAnswerException e ? e.tokensIn : -1;
			int out = cause instanceof EmptyAnswerException e ? e.tokensOut : -1;
			String finish = cause instanceof EmptyAnswerException e ? e.finishReason : null;
			logCall(opt, model, new Completion("", reported, latencyMs, in, out, finish, seed, null), "error", cause.getClass().getSimpleName() + ": " + cause.getMessage());
		});
	}

	private static int intOr(JsonObject o, String key, int fallback) {
		try {
			return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : fallback;
		} catch (Exception e) {
			return fallback;
		}
	}

	private static final String CALLS_HEADER = "timestamp,kind,tag,model_requested,model_reported,status,latency_ms,tokens_in,tokens_out,finish_reason,seed,log_file,error\n";

	/** One row per model call in logs/aibuilder/calls.csv (latency, model name, tokens), whether or not conversation logging is on. */
	private static synchronized void logCall(Options opt, String requested, Completion c, String status, String error) {
		try {
			Path dir = Path.of("logs", "aibuilder");
			Files.createDirectories(dir);
			Path file = dir.resolve("calls.csv");
			if (!Files.exists(file))
				Files.writeString(file, CALLS_HEADER, StandardCharsets.UTF_8);
			String row = String.join(",", csv(LocalDateTime.now().toString()), csv(opt.kind()), csv(opt.tag()), csv(requested), csv(c.model()), csv(status), String.valueOf(c.latencyMs()),
					c.tokensIn() < 0 ? "" : String.valueOf(c.tokensIn()), c.tokensOut() < 0 ? "" : String.valueOf(c.tokensOut()), csv(c.finishReason()),
					c.seed() < 0 ? "" : String.valueOf(c.seed()), csv(c.logFile()), csv(truncate(error, 300))) + "\n";
			Files.writeString(file, row, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
		} catch (Exception e) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Could not write calls.csv", e);
		}
	}

	/**
	 * The result of a talk-history compaction, as an extra calls.csv row after the summary call's own row: kind "compact",
	 * status "applied", tag "before=N after=M turns=K" (prompt tokens of the conversation before and after, estimated
	 * from the text unless the server reported them, and the number of turns folded into the memory note).
	 */
	public static synchronized void logCompaction(String model, int before, int after, int turns) {
		try {
			Path dir = Path.of("logs", "aibuilder");
			Files.createDirectories(dir);
			Path file = dir.resolve("calls.csv");
			if (!Files.exists(file))
				Files.writeString(file, CALLS_HEADER, StandardCharsets.UTF_8);
			String row = String.join(",", csv(LocalDateTime.now().toString()), "compact", csv("before=" + before + " after=" + after + " turns=" + turns), csv(model), "",
					"applied", "", "", "", "", "", "", "") + "\n";
			Files.writeString(file, row, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
		} catch (Exception e) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Could not write calls.csv", e);
		}
	}

	/** Quotes a CSV field if needed. Null becomes empty. */
	public static String csv(@Nullable Object v) {
		if (v == null)
			return "";
		String s = String.valueOf(v);
		if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r"))
			return "\"" + s.replace("\"", "\"\"") + "\"";
		return s;
	}

	/** Pulls the JSON object out of a model answer: strips <think> blocks, code fences and surrounding prose. */
	public static String extractJson(String text) {
		String t = text.replaceAll("(?s)<think>.*?</think>", "").trim();
		int start = t.indexOf('{');
		int end = t.lastIndexOf('}');
		if (start < 0 || end <= start)
			throw new LlmException("The model did not return a JSON object. It said: " + truncate(t, 300));
		return t.substring(start, end + 1);
	}

	/** Writes logs/aibuilder/&lt;time&gt;[-&lt;tag&gt;].md and returns its file name (null if logging is off or failed). */
	private static @Nullable String log(List<Message> messages, String answer, Options opt, String model, long latencyMs, int tokensIn, int tokensOut, @Nullable String finish, long seed) {
		if (!AIBuilderConfig.get().logConversations)
			return null;
		try {
			Path dir = Path.of("logs", "aibuilder");
			Files.createDirectories(dir);
			StringBuilder sb = new StringBuilder();
			for (Message m : messages) {
				if (m.role().equals("system"))
					continue; // the system prompt is in config/aibuilder/system_prompt.md
				sb.append("## ").append(m.role()).append("\n").append(m.content()).append("\n\n");
			}
			sb.append("## response\n").append(answer).append("\n\n");
			sb.append("## metrics\n").append("kind: ").append(opt.kind()).append("\nrun: ").append(opt.tag() == null ? "" : opt.tag()).append("\nmodel: ").append(model)
					.append("\nlatency_ms: ").append(latencyMs).append("\ntokens_in: ").append(tokensIn < 0 ? "not reported" : tokensIn).append("\ntokens_out: ")
					.append(tokensOut < 0 ? "not reported" : tokensOut).append("\nfinish_reason: ").append(finish == null ? "not reported" : finish).append("\nseed: ")
					.append(seed < 0 ? "none" : seed).append("\njson_schema: ").append(opt.jsonSchema() != null).append("\n");
			String tag = opt.tag() == null ? "" : "-" + opt.tag().replaceAll("[^A-Za-z0-9._-]", "_");
			String name = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + tag + ".md";
			Files.writeString(dir.resolve(name), sb.toString(), StandardCharsets.UTF_8);
			return name;
		} catch (Exception e) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Could not write conversation log", e);
			return null;
		}
	}

	public static String truncate(String s, int max) {
		if (s == null)
			return "";
		return s.length() <= max ? s : s.substring(0, max) + "...";
	}

	public static class LlmException extends RuntimeException {
		public LlmException(String msg) {
			super(msg);
		}
	}

	/** The server answered but with no content. Counted as a failure of the run (not of the infrastructure). */
	public static class EmptyAnswerException extends LlmException {
		final long latencyMs;
		final String model;
		final int tokensIn, tokensOut;
		final @Nullable String finishReason;

		EmptyAnswerException(String msg, long latencyMs, String model, int tokensIn, int tokensOut, @Nullable String finishReason) {
			super(msg);
			this.latencyMs = latencyMs;
			this.model = model;
			this.tokensIn = tokensIn;
			this.tokensOut = tokensOut;
			this.finishReason = finishReason;
		}
	}
}
