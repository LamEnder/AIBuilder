package net.mcreator.aibuilder.builder.train;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.mcreator.aibuilder.builder.AIBuilderConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The "teacher" model that writes training plans: config/aibuilder/teacher.json.
 * Kept apart from aibuilder.json so Jen's own settings are never touched. It holds an API key: never commit it
 * (it is in .gitignore).
 */
public final class TeacherConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	/** OpenAI-compatible base URL, without /chat/completions (e.g. https://api.openai.com/v1, https://openrouter.ai/api/v1). */
	public String baseUrl = "";
	public String apiKey = "";
	/** Model id as the provider names it. */
	public String model = "";
	public double temperature = 0.2;
	/** Max tokens per answer (plans can be long). 0 = provider default. */
	public int maxTokens = 16000;
	public int timeoutSeconds = 600;
	/** Seed sent with every request where the provider supports it (-1 = none). */
	public long seed = 1000;
	/** Repair rounds after failed validation or failed redstone tests, as Jen does (S1 = 2). */
	public int repairAttempts = 2;
	/** Extra HTTP headers, e.g. {"HTTP-Referer": "...", "X-Title": "AIBuilder"} for OpenRouter. */
	public Map<String, String> extraHeaders = new LinkedHashMap<>();

	public static Path file() {
		return AIBuilderConfig.dir().resolve("teacher.json");
	}

	/** Reads teacher.json, creating it with empty values the first time. */
	public static TeacherConfig load() throws IOException {
		Path f = file();
		if (!Files.exists(f)) {
			Files.createDirectories(f.getParent());
			Files.writeString(f, GSON.toJson(new TeacherConfig()), StandardCharsets.UTF_8);
		}
		TeacherConfig c = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), TeacherConfig.class);
		if (c == null)
			c = new TeacherConfig();
		if (c.extraHeaders == null)
			c.extraHeaders = new LinkedHashMap<>();
		return c;
	}

	public boolean ready() {
		return !baseUrl.isBlank() && !model.isBlank();
	}

	/** Jen's settings with the endpoint and sampling replaced by the teacher's, for use as an in-memory override. */
	public AIBuilderConfig apply(AIBuilderConfig base) {
		AIBuilderConfig c = base.copy();
		c.baseUrl = baseUrl;
		c.apiKey = apiKey;
		c.model = model;
		c.temperature = temperature;
		c.maxTokens = maxTokens;
		c.timeoutSeconds = timeoutSeconds;
		c.seed = seed;
		c.jsonMode = false;
		c.extraHeaders = new LinkedHashMap<>(extraHeaders);
		return c;
	}
}
