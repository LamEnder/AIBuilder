package net.mcreator.aibuilder.builder.library;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.plan.BuildPlan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Training data for actually fine-tuning a model outside the game (Unsloth, Axolotl, MLX, OpenAI fine-tuning...).
 * Files are JSONL in the common chat format: {"messages":[{"role":"system",...},{"role":"user",...},{"role":"assistant",...}]}
 *
 * - training/verified_builds.jsonl  - every model build that worked (all redstone tests passed), appended automatically
 * - training/library_dataset.jsonl  - written by /aibuild library export from every described library design
 */
public final class TrainingData {
	private TrainingData() {
	}

	/** Called when a model-designed build finished and all its tests passed (or it had none and isn't redstone). */
	public static void recordVerifiedBuild(String prompt, BuildPlan plan, int testsPassed) {
		if (!AIBuilderConfig.get().recordTrainingData || prompt == null || prompt.isBlank())
			return;
		JsonObject line = example(prompt, plan.json);
		JsonObject meta = new JsonObject();
		meta.addProperty("name", plan.name);
		meta.addProperty("blocks", plan.blocks.size());
		meta.addProperty("tests_passed", testsPassed);
		meta.addProperty("redstone", plan.isRedstone());
		meta.addProperty("time", Instant.now().toString());
		line.add("meta", meta);
		append("verified_builds.jsonl", line);
	}

	/** Writes one example per library design that has a description. Returns how many were written. */
	public static int exportLibrary() throws IOException {
		Path out = BlueprintLibrary.trainingDir().resolve("library_dataset.jsonl");
		Files.createDirectories(out.getParent());
		StringBuilder sb = new StringBuilder();
		int n = 0;
		for (BlueprintLibrary.Entry e : BlueprintLibrary.all()) {
			if (e.description.isBlank())
				continue;
			try {
				BuildPlan p = e.plan();
				if (p.blocks.size() > 4000)
					continue; // too long for a useful training example
				sb.append(example(e.description, p.json)).append('\n');
				n++;
			} catch (IOException ex) {
				AibuilderMod.LOGGER.warn("[AIBuilder] skipped {} in export: {}", e.name, ex.getMessage());
			}
		}
		Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
		return n;
	}

	private static JsonObject example(String prompt, String planJson) {
		JsonArray messages = new JsonArray();
		messages.add(msg("system", AIBuilderConfig.systemPrompt()));
		messages.add(msg("user", "Build this: " + prompt));
		messages.add(msg("assistant", planJson.replaceAll("\\s*\\n\\s*", "")));
		JsonObject o = new JsonObject();
		o.add("messages", messages);
		return o;
	}

	private static JsonObject msg(String role, String content) {
		JsonObject o = new JsonObject();
		o.addProperty("role", role);
		o.addProperty("content", content);
		return o;
	}

	private static synchronized void append(String file, JsonObject line) {
		try {
			Path out = BlueprintLibrary.trainingDir().resolve(file);
			Files.createDirectories(out.getParent());
			Files.writeString(out, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Could not write training data", e);
		}
	}
}
