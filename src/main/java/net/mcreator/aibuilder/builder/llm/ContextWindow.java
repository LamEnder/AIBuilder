package net.mcreator.aibuilder.builder.llm;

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
import java.time.Duration;
import java.util.List;
import java.util.Locale;

/**
 * The context length the talk/planner model is loaded with. LM Studio reports it in its own REST API
 * (GET &lt;server&gt;/api/v0/models: "loaded_context_length" of each loaded model); other servers don't, so then config
 * {@code contextTokens} is used. Refreshed in the background with every model-status check.
 */
public final class ContextWindow {
	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).version(HttpClient.Version.HTTP_1_1).build();
	/** Loaded context length reported by the server, or -1 if unknown. */
	private static volatile int loaded = -1;
	private static volatile boolean fetching;

	private ContextWindow() {
	}

	/** Context length to plan with: the loaded one if the server reported it, else config contextTokens (default 8192). */
	public static int tokens() {
		int l = loaded;
		if (l > 0)
			return l;
		int c = AIBuilderConfig.get().contextTokens;
		return c > 0 ? c : 8192;
	}

	public static boolean reported() {
		return loaded > 0;
	}

	/** Rough token estimate of a prompt (chars / 3.5, plus a few tokens per message for the chat template). */
	public static int estimate(List<LlmClient.Message> msgs) {
		long chars = 0;
		for (LlmClient.Message m : msgs)
			chars += m.content().length();
		return (int) Math.ceil(chars / 3.5) + 8 * msgs.size();
	}

	/** Asks LM Studio for the loaded context length (async). Unknown answers leave the last value in place. */
	public static void refresh() {
		if (fetching)
			return;
		AIBuilderConfig cfg = AIBuilderConfig.get();
		String base = cfg.baseUrl.replaceAll("/+$", "").replaceAll("/v1$", "");
		String wanted = (cfg.talkModel == null || cfg.talkModel.isBlank() ? cfg.model : cfg.talkModel).trim();
		HttpRequest.Builder req;
		try {
			req = HttpRequest.newBuilder(URI.create(base + "/api/v0/models")).timeout(Duration.ofSeconds(5)).GET();
		} catch (IllegalArgumentException e) {
			return;
		}
		if (cfg.apiKey != null && !cfg.apiKey.isBlank())
			req.header("Authorization", "Bearer " + cfg.apiKey.trim());
		fetching = true;
		HTTP.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).whenComplete((resp, err) -> {
			fetching = false;
			if (err != null || resp.statusCode() / 100 != 2)
				return;
			int found = parse(resp.body(), wanted);
			if (found > 0 && found != loaded) {
				AibuilderMod.LOGGER.info("[AIBuilder] Loaded context length of {}: {} tokens", wanted.isEmpty() ? "the model" : wanted, found);
				loaded = found;
			}
		});
	}

	/** loaded_context_length of the wanted model (or of the first loaded non-embedding model if none is wanted); -1 if absent. */
	static int parse(String body, String wanted) {
		try {
			JsonElement root = JsonParser.parseString(body);
			if (!root.isJsonObject() || !root.getAsJsonObject().has("data"))
				return -1;
			int first = -1;
			for (JsonElement e : root.getAsJsonObject().getAsJsonArray("data")) {
				JsonObject m = e.getAsJsonObject();
				if (!m.has("loaded_context_length") || !"loaded".equals(m.has("state") ? m.get("state").getAsString() : "loaded"))
					continue;
				String id = m.has("id") ? m.get("id").getAsString() : "";
				if (id.toLowerCase(Locale.ROOT).contains("embed") || m.has("type") && m.get("type").getAsString().equals("embeddings"))
					continue;
				int len = m.get("loaded_context_length").getAsInt();
				if (!wanted.isEmpty() && id.equals(wanted))
					return len;
				if (first < 0)
					first = len;
			}
			return wanted.isEmpty() ? first : -1;
		} catch (RuntimeException ex) {
			return -1;
		}
	}
}
