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
	public int timeoutSeconds = 300;
	/** Extra HTTP headers, e.g. {"HTTP-Referer": "...", "X-Title": "AIBuilder"} for OpenRouter. */
	public Map<String, String> extraHeaders = new LinkedHashMap<>();

	// ---- talking and planning (one schema-constrained call per player message: reply, action and build spec) ----
	/** Model for talk and planning. Empty = same as "model". */
	public String talkModel = "";
	public double talkTemperature = 0.7;
	public int talkMaxTokens = 400;
	/**
	 * "reasoning_effort" sent with every call ("" or "default" = not sent). "none" keeps replies to about 2 s with Qwen3.5-9B
	 * (with thinking on they took a median 37 s and often ran past talkMaxTokens; misc/eval/results/summary.csv).
	 */
	public String talkReasoningEffort = "none";
	/**
	 * How many recent turns (player message + Jen's answer) are sent word for word. Older turns are folded into Jen's memory
	 * note by a short summary call (kind "compact"); the last 4 turns are never summarized.
	 */
	public int talkKeepTurns = 10;
	/** Context length to plan with when the server doesn't report the loaded one (LM Studio: GET /api/v0/models). */
	public int contextTokens = 8192;
	/** Compact the talk history when a call's prompt used more than this share of the context. */
	public double compactAt = 0.6;
	/** Players within this many blocks of Jen also see her replies. */
	public int talkHearingRadius = 32;
	/** Research switch S4: send the [Game state] note (time, weather, biome, Jen's activity, nearby mobs, recent events) with each chat message. */
	public boolean talkGameState = true;

	// ---- measurement ----
	/** Random seed sent with every model request (-1 = don't send one). The benchmark harness sets it per run. */
	public long seed = -1;

	// ---- plan limits (generated, composed and library plans) ----
	/** Hard cap on blocks in a single plan (after expanding fills). */
	public int maxBlocks = 30000;
	/** Largest allowed size along any axis. */
	public int maxSize = 96;

	// ---- voxel generator (roadmap Phase C, post-study; model files in config/aibuilder/generator/) ----
	/** MaskGIT decoding steps (0 = the value in generator.json). */
	public int generatorSteps = 0;
	/** Classifier-free guidance strength (0 = off). */
	public double generatorGuidance = 2.0;
	/** Sampling temperature for the generator's code choices (0.5 with guidance 2: best stair/furniture balance in the voxel-v2b sweep). */
	public double generatorTemperature = 0.5;
	/**
	 * Subtracted from the STAIRS and SLAB shape logits before the decoder's argmax (0 = off). Needs a vq_decoder.onnx with a
	 * "shape_bias" input (export_onnx.py since voxel-v2b); older decoders ignore it.
	 */
	public double generatorStairBias = 1.0;
	/** For pool / fountain / pond requests: fill the largest open-top basin of the generated build with water. */
	public boolean generatorPoolFill = true;
	/** Clean up generated builds: stray stairs, floating pieces, furniture kept indoors and a basic set placed inside. */
	public boolean generatorCleanup = true;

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
	/**
	 * Vague build requests ("a house", "build something"): "ask" = up to 2 clickable questions first (no answer in 60 s or
	 * "surprise me" builds with defaults); "draft" = build with defaults, then offer quick changes; "off" = never ask.
	 */
	public String clarify = "ask";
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
			com.google.gson.JsonObject onDisk = null;
			if (Files.exists(file)) {
				String text = Files.readString(file, StandardCharsets.UTF_8);
				AIBuilderConfig loaded = GSON.fromJson(text, AIBuilderConfig.class);
				if (loaded != null)
					cfg = loaded;
				com.google.gson.JsonElement e = com.google.gson.JsonParser.parseString(text);
				onDisk = e.isJsonObject() ? e.getAsJsonObject() : null;
			}
			// write back only to ADD options the file does not have yet. Keys the file already has, including keys this
			// version no longer knows (removed options), are left exactly as they are; the file is untouched when nothing is new.
			com.google.gson.JsonObject defaults = GSON.toJsonTree(cfg).getAsJsonObject();
			if (onDisk == null)
				Files.writeString(file, GSON.toJson(defaults), StandardCharsets.UTF_8);
			else {
				boolean added = false;
				for (var entry : defaults.entrySet())
					if (!onDisk.has(entry.getKey())) {
						onDisk.add(entry.getKey(), entry.getValue());
						added = true;
					}
				if (added)
					Files.writeString(file, GSON.toJson(onDisk), StandardCharsets.UTF_8);
			}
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

	// config/aibuilder/system_prompt.md (the old block-writing prompt) is no longer read since builds stopped going through a
	// plan-writing model (6 Dec 2026). The file is left in place for later use (survival tasks).
}
