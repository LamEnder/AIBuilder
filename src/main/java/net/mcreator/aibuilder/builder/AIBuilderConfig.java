package net.mcreator.aibuilder.builder;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import net.neoforged.fml.loading.FMLPaths;

import net.mcreator.aibuilder.AibuilderMod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Plain JSON config stored at config/aibuilder/aibuilder.json. Reload in-game with /aibuild reload.
 * Works with any OpenAI-compatible endpoint: Ollama, LM Studio, llama.cpp server, vLLM, OpenRouter, OpenAI...
 */
public class AIBuilderConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	// ---- model endpoint ----
	/** Base URL of the OpenAI-compatible API, WITHOUT the trailing /chat/completions. */
	public String baseUrl = "http://localhost:1234/v1";
	/** API key (sent as "Authorization: Bearer ..."). Leave empty for local servers. */
	public String apiKey = "";
	/** Model id as the server lists it. Empty = use the first model loaded on the server (GET /models). */
	public String model = "";
	public double temperature = 0.2;
	/** Max tokens per build answer. 0 = let the server decide (LM Studio: up to the loaded context length). */
	public int maxTokens = 0;
	public int timeoutSeconds = 300;
	/** Sends response_format={"type":"json_object"}. LM Studio rejects this, so it is off by default; JSON is extracted from the reply either way. */
	public boolean jsonMode = false;
	/** Sent as "reasoning_effort" when not empty. "none" switches off hidden thinking (LM Studio, Qwen3.5): much faster and steadier answers. */
	public String reasoningEffort = "";
	/** Extra HTTP headers, e.g. {"HTTP-Referer": "...", "X-Title": "AIBuilder"} for OpenRouter. */
	public Map<String, String> extraHeaders = new LinkedHashMap<>();

	// ---- talking (uses the same OpenAI-compatible server as building) ----
	/** Model for conversation. Empty = same as "model". A small fast model is fine here. */
	public String talkModel = "";
	public double talkTemperature = 0.7;
	public int talkMaxTokens = 400;
	/**
	 * (post-study) "reasoning_effort" for chat replies only; "default" = use reasoningEffort. "none" keeps replies to about 2 s
	 * with Qwen3.5-9B (with thinking on they took a median 37 s and often ran past talkMaxTokens; misc/eval/results/summary.csv).
	 */
	public String talkReasoningEffort = "none";
	/** How many previous messages (player + Jen) are sent along as memory. */
	public int talkHistory = 12;
	/** Players within this many blocks of Jen also see her replies. */
	public int talkHearingRadius = 32;
	/** Research switch S4: send the [Game state] note (time, weather, biome, Jen's activity, nearby mobs, recent events) with each chat message. */
	public boolean talkGameState = true;
	/** Research switch S5: constrain chat replies with a JSON schema (LM Studio response_format json_schema) instead of prompt instructions only. */
	public boolean talkSchemaOutput = false;
	/** Roadmap Phase D (post-study): talk replies with action "build" also carry a "spec" object (kind, footprint, floors, roof, style, features, modules). */
	public boolean talkSpec = true;

	// ---- measurement ----
	/** Random seed sent with every model request (-1 = don't send one). The benchmark harness sets it per run. */
	public long seed = -1;

	// ---- design loop ----
	/** How many times the model may repair a plan that fails validation or in-world redstone tests. */
	public int maxRepairAttempts = 2;
	/** Hard cap on blocks in a single plan (after expanding fills). */
	public int maxBlocks = 30000;
	/** Largest allowed size along any axis. */
	public int maxSize = 96;

	// ---- voxel generator (roadmap Phase C, post-study; model files in config/aibuilder/generator/) ----
	/** Use the voxel generator when it is installed: the "generate" plan op, and talk builds with a spec go straight to it (no plan model call). */
	public boolean useGenerator = true;
	/** MaskGIT decoding steps (0 = the value in generator.json). */
	public int generatorSteps = 0;
	/** Classifier-free guidance strength (0 = off). */
	public double generatorGuidance = 2.0;
	/** Sampling temperature for the generator's code choices. */
	public double generatorTemperature = 1.0;

	// ---- blueprint library ----
	/** How many relevant library designs are shown to the model in full with each build request (0 = don't use the library). */
	public int libraryExamples = 2;
	/** Library designs bigger than this are only listed by name, not shown in full (keeps prompts small). */
	public int libraryExampleMaxBlocks = 600;
	/** Append every build that finished successfully (all tests passed) to config/aibuilder/training/verified_builds.jsonl. */
	public boolean recordTrainingData = true;

	// ---- building ----
	/** Blocks Jen places per action. */
	public int blocksPerAction = 1;
	/** Ticks between actions (20 ticks = 1 second). */
	public int ticksPerAction = 2;
	/** How far (blocks) Jen can reach when placing. */
	public double reach = 5.0;
	/** Jen flies (no gravity) while building, so she can reach overhangs, ceilings and tall walls. */
	public boolean flyWhileBuilding = true;
	/** Flying speed in blocks per tick (0.35 is about a creative-mode player). */
	public double flySpeed = 0.35;
	/** When her own build boxes her in, she passes through blocks until she is free again. */
	public boolean phaseWhenStuck = true;
	/** Distance in front of the player where the structure's near edge starts. */
	public int buildDistance = 3;
	/** Clear (set to air) blocks inside the plan's bounding box (y >= 0) that the plan does not fill. */
	public boolean clearBoundingBox = true;
	/** Run the redstone tests the model provides after building, and repair on failure. */
	public boolean runRedstoneTests = true;

	// ---- interaction ----
	/** Only one Jen may exist per world. Extra spawn eggs bring the existing Jen to you instead. */
	public boolean singleJen = true;
	/** Chat messages starting with this word (e.g. "Jen, build a tower") are sent to Jen. Empty disables. */
	public String chatTrigger = "jen";
	/** Only operators can use /aibuild. */
	public boolean opOnly = false;
	/** Save every prompt + model response under logs/aibuilder/ for debugging. */
	public boolean logConversations = true;

	// ---- when the model is offline ----
	/** Check the model server in the background and fall back (idle activities, quick answers) while it is unreachable. Never during a benchmark. */
	public boolean offlineFallback = true;
	/** Seconds between background checks of the model server (GET /models). */
	public int modelCheckSeconds = 30;
	/** While offline: place torches near the owner where it is dark enough for mobs to spawn. */
	public boolean idleLightDarkSpots = true;
	/** While offline: carry dropped items near the owner into the nearest chest or barrel. */
	public boolean idleTidyItems = true;

	private static AIBuilderConfig instance;
	/** In-memory settings used by the benchmark harness for one condition. Never written to aibuilder.json. */
	private static volatile AIBuilderConfig override;

	public static AIBuilderConfig get() {
		AIBuilderConfig o = override;
		if (o != null)
			return o;
		if (instance == null)
			reload();
		return instance;
	}

	/** The user's own settings from aibuilder.json, ignoring any benchmark override. */
	public static AIBuilderConfig file() {
		if (instance == null)
			reload();
		return instance;
	}

	/** A detached copy, e.g. to change switches for a benchmark run without touching the file. */
	public AIBuilderConfig copy() {
		AIBuilderConfig c = GSON.fromJson(GSON.toJson(this), AIBuilderConfig.class);
		if (c.extraHeaders == null)
			c.extraHeaders = new LinkedHashMap<>();
		return c;
	}

	public static void setOverride(AIBuilderConfig cfg) {
		override = cfg;
	}

	public static void clearOverride() {
		override = null;
	}

	public static Path dir() {
		Path config = FMLPaths.CONFIGDIR.get();
		return (config != null ? config : Path.of("config")).resolve("aibuilder");
	}

	public static synchronized void reload() {
		Path file = dir().resolve("aibuilder.json");
		AIBuilderConfig cfg = new AIBuilderConfig();
		try {
			Files.createDirectories(dir());
			if (Files.exists(file)) {
				AIBuilderConfig loaded = GSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), AIBuilderConfig.class);
				if (loaded != null)
					cfg = loaded;
			}
			// write back so new options appear in the file
			Files.writeString(file, GSON.toJson(cfg), StandardCharsets.UTF_8);
		} catch (Exception e) {
			AibuilderMod.LOGGER.error("[AIBuilder] Could not read {}, using defaults", file, e);
		}
		if (cfg.extraHeaders == null)
			cfg.extraHeaders = new LinkedHashMap<>();
		instance = cfg;
	}

	/** Talk persona prompt: config/aibuilder/talk_prompt.md (created from the built-in default on first run). */
	public static String talkPrompt() {
		Path file = dir().resolve("talk_prompt.md");
		try {
			if (!Files.exists(file)) {
				Files.createDirectories(dir());
				Files.writeString(file, net.mcreator.aibuilder.builder.talk.TalkPrompt.DEFAULT, StandardCharsets.UTF_8);
			}
			return Files.readString(file, StandardCharsets.UTF_8);
		} catch (IOException e) {
			return net.mcreator.aibuilder.builder.talk.TalkPrompt.DEFAULT;
		}
	}

	/** System prompt: config/aibuilder/system_prompt.md (created from the built-in default on first run). */
	public static String systemPrompt() {
		Path file = dir().resolve("system_prompt.md");
		try {
			if (!Files.exists(file)) {
				Files.createDirectories(dir());
				Files.writeString(file, SystemPrompt.DEFAULT, StandardCharsets.UTF_8);
			}
			return Files.readString(file, StandardCharsets.UTF_8);
		} catch (IOException e) {
			AibuilderMod.LOGGER.error("[AIBuilder] Could not read system prompt, using built-in default", e);
			return SystemPrompt.DEFAULT;
		}
	}
}
