package net.mcreator.aibuilder.builder.bench;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.neoforged.fml.loading.FMLPaths;

import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.llm.LlmClient;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Benchmark files: the task list, the labeled utterances, the fixed start position, and the CSV run records.
 * Everything lives in one "benchmark" folder (see {@link #dir()}), described in benchmark/README.md.
 */
public final class BenchData {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	/** One benchmark item: a build task (v2-build) or a labeled utterance (v2-talk). */
	public record Item(String id, String tier, String text, @Nullable String label, boolean inExp3b) {
	}

	/** Where every build starts: the player stands here, facing this way. */
	public record Start(String dimension, double x, double y, double z, float yaw) {
	}

	/**
	 * Fields of the run record, bench v2 (planner -> library / redstone compiler / voxel generator). The study's Table V
	 * columns (first_pass_valid, repair_rounds, ...) belong to the old pipeline, kept on the tag study-v1.
	 */
	public static final List<String> COLUMNS = List.of(
			"run_id", "experiment", "task_id", "tier", "model", "condition", "repeat", "seed",
			// planner call
			"planner_valid", "action_pred", "action_true", "action_lenient", "spec_present", "route",
			// computed plan and build
			"plan_valid", "problems", "error_types", "build_completed", "blocks_placed", "self_tests_passed", "self_tests_passed_count", "self_tests_total",
			// human-rated later
			"functional_pass", "fidelity_score",
			// time and cost
			"planner_latency_s", "generate_s", "time_to_build_s", "latency_s", "tokens_in", "tokens_out", "calls", "wall_s",
			// bookkeeping
			"order_index", "model_requested", "failure", "failure_detail", "flagged", "flag_reason", "retry_of", "plan_file", "spec_json", "log_files", "started_at");

	private BenchData() {
	}

	/**
	 * The benchmark folder: &lt;game dir&gt;/benchmark, else the folder next to the game dir (in the dev setup that is
	 * the project's benchmark/ next to run/), else config/aibuilder/benchmark.
	 */
	public static Path dir() {
		Path game = FMLPaths.GAMEDIR.get().toAbsolutePath();
		Path inGame = game.resolve("benchmark");
		if (Files.isDirectory(inGame))
			return inGame;
		if (game.getParent() != null && Files.isDirectory(game.getParent().resolve("benchmark")))
			return game.getParent().resolve("benchmark");
		return AIBuilderConfig.dir().resolve("benchmark");
	}

	public static Path dataDir() {
		return dir().resolve("data");
	}

	// ------------------------------------------------------------------ tasks and utterances

	/** benchmark/tasks.json: {"tasks": [{"task_id", "tier": simple|compound|redstone, "prompt", "features": [...], "functional_spec"}]} */
	public static List<Item> tasks() throws IOException {
		Path f = dir().resolve("tasks.json");
		if (!Files.exists(f))
			throw new IOException("Missing " + f + " (see benchmark/README.md; tasks.example.json shows the format)");
		JsonElement root = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8));
		JsonArray arr = root.isJsonArray() ? root.getAsJsonArray() : root.getAsJsonObject().getAsJsonArray("tasks");
		if (arr == null)
			throw new IOException(f + " has no \"tasks\" array");
		List<Item> out = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		for (JsonElement e : arr) {
			JsonObject o = e.getAsJsonObject();
			String id = str(o, "task_id"), tier = str(o, "tier").toLowerCase(Locale.ROOT), prompt = str(o, "prompt");
			if (id.isBlank() || prompt.isBlank())
				throw new IOException(f + ": every task needs \"task_id\" and \"prompt\" (" + o + ")");
			if (!List.of("simple", "compound", "redstone").contains(tier))
				throw new IOException(f + ": task " + id + " has tier \"" + tier + "\" (use simple, compound or redstone)");
			if (!ids.add(id))
				throw new IOException(f + ": task_id " + id + " is used twice");
			out.add(new Item(id, tier, prompt, null, false));
		}
		return out;
	}

	/** benchmark/utterances.csv: utterance_id,text,label[,category][,exp3b] with label among Jen's actions (the exp3b column is ignored by bench v2). */
	public static List<Item> utterances() throws IOException {
		Path f = dir().resolve("utterances.csv");
		if (!Files.exists(f))
			throw new IOException("Missing " + f + " (see benchmark/README.md; utterances.example.csv shows the format)");
		List<List<String>> rows = parseCsv(Files.readString(f, StandardCharsets.UTF_8));
		if (rows.isEmpty())
			throw new IOException(f + " is empty");
		List<String> head = rows.get(0).stream().map(h -> h.trim().toLowerCase(Locale.ROOT)).toList();
		int iId = head.indexOf("utterance_id"), iText = head.indexOf("text"), iLabel = head.indexOf("label"), iCat = head.indexOf("category"), i3b = head.indexOf("exp3b");
		if (iId < 0 || iText < 0 || iLabel < 0)
			throw new IOException(f + ": the header needs utterance_id, text and label");
		List<Item> out = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		for (int r = 1; r < rows.size(); r++) {
			List<String> row = rows.get(r);
			if (row.stream().allMatch(String::isBlank))
				continue;
			String id = get(row, iId), label = get(row, iLabel).toLowerCase(Locale.ROOT);
			if (!net.mcreator.aibuilder.builder.talk.TalkManager.ACTIONS.contains(label))
				throw new IOException(f + " line " + (r + 1) + ": label \"" + label + "\" is not one of " + net.mcreator.aibuilder.builder.talk.TalkManager.ACTIONS);
			if (!ids.add(id))
				throw new IOException(f + ": utterance_id " + id + " is used twice");
			String b = i3b < 0 ? "" : get(row, i3b).toLowerCase(Locale.ROOT);
			out.add(new Item(id, iCat < 0 ? "" : get(row, iCat), get(row, iText), label, b.equals("1") || b.equals("true") || b.equals("yes") || b.equals("y")));
		}
		return out;
	}

	private static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim() : "";
	}

	private static String get(List<String> row, int i) {
		return i < row.size() ? row.get(i).trim() : "";
	}

	/** RFC 4180 CSV: quoted fields, doubled quotes, commas and line breaks inside quotes. Strips a UTF-8 BOM. */
	public static List<List<String>> parseCsv(String text) {
		if (text.startsWith("﻿"))
			text = text.substring(1);
		List<List<String>> rows = new ArrayList<>();
		List<String> row = new ArrayList<>();
		StringBuilder field = new StringBuilder();
		boolean quoted = false;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (quoted) {
				if (c == '"') {
					if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
						field.append('"');
						i++;
					} else
						quoted = false;
				} else
					field.append(c);
			} else if (c == '"')
				quoted = true;
			else if (c == ',') {
				row.add(field.toString());
				field.setLength(0);
			} else if (c == '\n' || c == '\r') {
				if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n')
					i++;
				row.add(field.toString());
				field.setLength(0);
				rows.add(row);
				row = new ArrayList<>();
			} else
				field.append(c);
		}
		if (field.length() > 0 || !row.isEmpty()) {
			row.add(field.toString());
			rows.add(row);
		}
		return rows;
	}

	// ------------------------------------------------------------------ start position

	public static @Nullable Start start() {
		Path f = dataDir().resolve("start.json");
		try {
			return Files.exists(f) ? GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), Start.class) : null;
		} catch (Exception e) {
			return null;
		}
	}

	public static void saveStart(Start s) throws IOException {
		Files.createDirectories(dataDir());
		Files.writeString(dataDir().resolve("start.json"), GSON.toJson(s), StandardCharsets.UTF_8);
	}

	// ------------------------------------------------------------------ run records

	public static Path csvFile(String experiment) {
		return dataDir().resolve(experiment + ".csv");
	}

	/** Appends one run record to benchmark/data/&lt;experiment&gt;.csv, writing the header first if the file is new. */
	public static synchronized void append(String experiment, Map<String, Object> values) throws IOException {
		Path f = csvFile(experiment);
		Files.createDirectories(f.getParent());
		if (!Files.exists(f))
			Files.writeString(f, String.join(",", COLUMNS) + "\n", StandardCharsets.UTF_8);
		StringBuilder sb = new StringBuilder();
		for (String c : COLUMNS) {
			if (!sb.isEmpty())
				sb.append(',');
			sb.append(LlmClient.csv(values.get(c)));
		}
		Files.writeString(f, sb.append('\n').toString(), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
	}

	/**
	 * "task_id#repeat" of the runs already recorded for this experiment, condition and model and not flagged,
	 * so an interrupted condition can be resumed without repeating finished runs.
	 */
	public static Set<String> finished(String experiment, String condition, String model) {
		Set<String> done = new HashSet<>();
		Path f = csvFile(experiment);
		if (!Files.exists(f))
			return done;
		try {
			List<List<String>> rows = parseCsv(Files.readString(f, StandardCharsets.UTF_8));
			if (rows.isEmpty())
				return done;
			List<String> head = rows.get(0);
			int iTask = head.indexOf("task_id"), iRep = head.indexOf("repeat"), iCond = head.indexOf("condition"), iModel = head.indexOf("model_requested"), iFlag = head.indexOf("flagged");
			for (List<String> r : rows.subList(1, rows.size())) {
				if (r.size() < head.size())
					continue;
				if (r.get(iCond).equals(condition) && r.get(iModel).equals(model) && !r.get(iFlag).equals("1"))
					done.add(r.get(iTask) + "#" + r.get(iRep));
			}
		} catch (IOException ignored) {
		}
		return done;
	}

	public static void savePlan(String runId, String json) throws IOException {
		Path dir = dataDir().resolve("plans");
		Files.createDirectories(dir);
		Files.writeString(dir.resolve(runId + ".json"), json, StandardCharsets.UTF_8);
	}

	/** Empty-cell helpers for the CSV: null stays empty, booleans become 1/0. */
	public static @Nullable Object b(@Nullable Boolean v) {
		return v == null ? null : v ? 1 : 0;
	}

	public static Map<String, Object> row() {
		return new LinkedHashMap<>();
	}
}
