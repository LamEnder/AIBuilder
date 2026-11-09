package net.mcreator.aibuilder.builder.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;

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

	/** Per-request settings; {@link #forBuilding()} and {@link #forTalking()} read them from the config. */
	public record Options(String model, double temperature, int maxTokens, boolean jsonMode) {
		public static Options forBuilding() {
			AIBuilderConfig c = AIBuilderConfig.get();
			return new Options(c.model, c.temperature, c.maxTokens, c.jsonMode);
		}

		public static Options forTalking() {
			AIBuilderConfig c = AIBuilderConfig.get();
			return new Options(c.talkModel == null || c.talkModel.isBlank() ? c.model : c.talkModel, c.talkTemperature, c.talkMaxTokens, false);
		}
	}

	public static CompletableFuture<String> chat(List<Message> messages) {
		return chat(messages, Options.forBuilding());
	}

	public static CompletableFuture<String> chat(List<Message> messages, Options opt) {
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

	private static CompletableFuture<String> send(List<Message> messages, Options opt, String model, String base) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		JsonObject body = new JsonObject();
		body.addProperty("model", model);
		body.addProperty("temperature", opt.temperature());
		if (opt.maxTokens() > 0)
			body.addProperty("max_tokens", opt.maxTokens());
		body.addProperty("stream", false);
		if (opt.jsonMode()) {
			JsonObject fmt = new JsonObject();
			fmt.addProperty("type", "json_object");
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
		return HTTP.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).thenApply(resp -> {
			if (resp.statusCode() / 100 != 2)
				throw new LlmException("HTTP " + resp.statusCode() + " from " + url + ": " + truncate(resp.body(), 400));
			JsonObject json = JsonParser.parseString(resp.body()).getAsJsonObject();
			JsonArray choices = json.getAsJsonArray("choices");
			if (choices == null || choices.isEmpty())
				throw new LlmException("No choices in response: " + truncate(resp.body(), 400));
			JsonObject msg = choices.get(0).getAsJsonObject().getAsJsonObject("message");
			JsonElement content = msg == null ? null : msg.get("content");
			if (content == null || content.isJsonNull())
				throw new LlmException("Empty message content (is maxTokens too small for a reasoning model?)");
			String text = content.getAsString();
			log(logged, text);
			return text;
		});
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

	private static void log(List<Message> messages, String answer) {
		if (!AIBuilderConfig.get().logConversations)
			return;
		try {
			Path dir = Path.of("logs", "aibuilder");
			Files.createDirectories(dir);
			StringBuilder sb = new StringBuilder();
			for (Message m : messages) {
				if (m.role().equals("system"))
					continue; // the system prompt is in config/aibuilder/system_prompt.md
				sb.append("## ").append(m.role()).append("\n").append(m.content()).append("\n\n");
			}
			sb.append("## response\n").append(answer).append("\n");
			String name = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".md";
			Files.writeString(dir.resolve(name), sb.toString(), StandardCharsets.UTF_8);
		} catch (Exception e) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Could not write conversation log", e);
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
}
