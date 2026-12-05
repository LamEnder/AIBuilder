package net.mcreator.aibuilder.builder.train;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.BuildJob;
import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.builder.RedstoneTester;
import net.mcreator.aibuilder.builder.bench.BenchData;
import net.mcreator.aibuilder.builder.bench.BenchmarkHarness;
import net.mcreator.aibuilder.builder.bench.RunTrace;
import net.mcreator.aibuilder.builder.library.BlueprintLibrary;
import net.mcreator.aibuilder.builder.llm.LlmClient;
import net.mcreator.aibuilder.builder.llm.LlmClient.Message;
import net.mcreator.aibuilder.builder.plan.BuildPlan;
import net.mcreator.aibuilder.builder.plan.PlanParser;
import net.mcreator.aibuilder.builder.plan.PlanTransform;
import net.mcreator.aibuilder.builder.plan.PlanValidator;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Makes fine-tuning data by validator-filtered distillation: a teacher model (teacher.json) answers each training
 * prompt with Jen's own system prompt and request text; the plan must pass Jen's parser and validator, and a redstone
 * plan must also pass its own tests in the world (placed instantly, then removed). Failed plans get the same repair
 * feedback Jen gives, up to repairAttempts rounds. Only accepted plans become training examples.
 *
 * Input:  training/prompts.jsonl            {"id": "...", "tier": "simple|compound|redstone", "prompt": "..."}
 * Output: training/distill_accepted.jsonl   chat format {"messages": [...], "meta": {...}}
 *         training/distill_rejected.jsonl   {"id", "tier", "prompt", "reason", "error_types", "remaining_errors", ...}
 * Prompts already in either output file are skipped, so a stopped run resumes.
 */
public final class DistillGenerator {
	private record Prompt(String id, String tier, String text) {
	}

	private static final class Active {
		UUID playerId;
		TeacherConfig teacher;
		AIBuilderConfig cfg;
		final Deque<Prompt> queue = new ArrayDeque<>();
		int total, accepted, rejected;
		boolean stopping;
		@Nullable String current;
	}

	private static @Nullable Active active;

	private DistillGenerator() {
	}

	public static boolean running() {
		return active != null;
	}

	public static Path dir() {
		return BlueprintLibrary.trainingDir();
	}

	// ------------------------------------------------------------------ commands

	public static void check(Consumer<String> say) {
		say.accept("Training folder: " + dir());
		try {
			TeacherConfig t = TeacherConfig.load();
			say.accept("Teacher (" + TeacherConfig.file().getFileName() + "): " + (t.ready() ? t.model + " @ " + t.baseUrl + (t.apiKey.isBlank() ? " (no API key)" : " (API key set)")
					: "not set up: fill in baseUrl, model and apiKey in " + TeacherConfig.file()));
		} catch (Exception e) {
			say.accept("teacher.json: " + e.getMessage());
		}
		try {
			List<Prompt> p = prompts();
			Set<String> done = doneIds();
			Map<String, Integer> byTier = new LinkedHashMap<>();
			p.forEach(x -> byTier.merge(x.tier(), 1, Integer::sum));
			say.accept("prompts.jsonl: " + p.size() + " prompts " + byTier + ", " + p.stream().filter(x -> done.contains(x.id())).count() + " already done");
		} catch (IOException e) {
			say.accept(e.getMessage());
		}
		say.accept("Accepted so far: " + countLines("distill_accepted.jsonl") + ", rejected: " + countLines("distill_rejected.jsonl"));
	}

	public static void status(Consumer<String> say) {
		Active a = active;
		say.accept(a == null ? "No data generation is running."
				: a.accepted + a.rejected + " of " + a.total + " prompts done (" + a.accepted + " accepted, " + a.rejected + " rejected)" + (a.current == null ? "" : ". Now: " + a.current)
						+ (a.stopping ? " (stopping after this prompt)" : ""));
	}

	public static void stop(Consumer<String> say) {
		if (active == null) {
			say.accept("No data generation is running.");
			return;
		}
		active.stopping = true;
		say.accept("Stopping after the current prompt. Starting again resumes where it stopped.");
	}

	public static void start(ServerPlayer player, int limit, Consumer<String> say) {
		if (active != null) {
			say.accept("Data generation is already running. /aibuild train stop first.");
			return;
		}
		if (BenchmarkHarness.running()) {
			say.accept("A benchmark is running. Generate training data when it has finished.");
			return;
		}
		TeacherConfig t;
		List<Prompt> all;
		try {
			t = TeacherConfig.load();
			all = prompts();
		} catch (IOException e) {
			say.accept(e.getMessage());
			return;
		}
		if (!t.ready()) {
			say.accept("Set up the teacher first: baseUrl, model and apiKey in " + TeacherConfig.file());
			return;
		}
		Set<String> done = doneIds();
		Active a = new Active();
		a.playerId = player.getUUID();
		a.teacher = t;
		a.cfg = t.apply(AIBuilderConfig.file());
		for (Prompt p : all)
			if (!done.contains(p.id()) && (limit <= 0 || a.queue.size() < limit))
				a.queue.add(p);
		a.total = a.queue.size();
		if (a.total == 0) {
			say.accept("Every prompt in prompts.jsonl is already done (" + all.size() + ").");
			return;
		}
		active = a;
		say.accept("Generating training data for " + a.total + " prompts with " + t.model + " (" + t.repairAttempts + " repair rounds). Redstone plans are tested at "
				+ (BenchData.start() == null ? "your position" : "the benchmark start") + "; stay nearby so the area stays loaded.");
		MinecraftServer server = player.level().getServer();
		AibuilderMod.queueServerWork(1, () -> next(server));
	}

	public static void reset() {
		if (active != null)
			AIBuilderConfig.clearOverride();
		active = null;
	}

	// ------------------------------------------------------------------ loop (server thread)

	private static final class Attempt {
		final Prompt prompt;
		final List<Message> conversation = new ArrayList<>();
		final RunTrace trace;
		int repairsLeft;
		@Nullable BuildPlan plan;
		long testsPassed = -1, testsTotal = -1;

		Attempt(Prompt p, int repairs) {
			prompt = p;
			repairsLeft = repairs;
			trace = new RunTrace("distill-" + p.id());
		}
	}

	private static void next(MinecraftServer server) {
		Active a = active;
		if (a == null)
			return;
		if (a.stopping || a.queue.isEmpty()) {
			finish(server, a.stopping ? "stopped" : null);
			return;
		}
		Prompt p = a.queue.poll();
		a.current = p.id();
		AIBuilderConfig.setOverride(a.cfg);
		Attempt at = new Attempt(p, a.teacher.repairAttempts);
		at.conversation.add(Message.system(AIBuilderConfig.systemPrompt()));
		at.conversation.add(Message.user(BuilderManager.buildRequest(p.text())));
		ask(server, a, at);
	}

	private static void ask(MinecraftServer server, Active a, Attempt at) {
		LlmClient.Options opt = LlmClient.Options.forBuilding().withTag(at.trace.runId);
		LlmClient.complete(List.copyOf(at.conversation), opt).whenComplete((c, err) -> server.execute(() -> {
			if (err != null) {
				Throwable cause = err.getCause() != null ? err.getCause() : err;
				at.trace.callFailed(cause);
				if (at.trace.infrastructureFailure) {
					// the teacher is unreachable: stop instead of marking every prompt as rejected
					tell(server, a, "The teacher is unreachable (" + LlmClient.truncate(String.valueOf(cause.getMessage()), 200) + "). Stopping; start again to resume.");
					finish(server, "teacher unreachable");
					return;
				}
				reject(server, a, at, at.trace.failure);
				return;
			}
			at.trace.call(c);
			at.conversation.add(Message.assistant(c.text()));
			check(server, a, at, c.text());
		}));
	}

	private static void check(MinecraftServer server, Active a, Attempt at, String answer) {
		BuildPlan plan;
		try {
			plan = PlanParser.parse(LlmClient.extractJson(answer));
			PlanValidator.Result v = PlanValidator.validate(plan);
			if (!v.ok())
				throw new PlanParser.PlanException(v.errors());
		} catch (PlanParser.PlanException e) {
			at.trace.planInvalid(e.problems);
			repairOrReject(server, a, at, "Your plan has these problems:\n- " + String.join("\n- ", e.problems) + "\nFix every problem and return the COMPLETE corrected plan JSON.");
			return;
		} catch (LlmClient.LlmException e) {
			at.trace.planInvalid(List.of(String.valueOf(e.getMessage())));
			repairOrReject(server, a, at, "Your answer was not a JSON object. Answer with the plan JSON only.");
			return;
		}
		at.trace.planValid(plan.json);
		at.plan = plan;
		if (!plan.isRedstone() && !at.prompt.tier().equals("redstone")) {
			accept(server, a, at);
			return;
		}
		if (plan.tests.isEmpty()) {
			repairOrReject(server, a, at, "This is a redstone build but the plan has no \"tests\". Add tests that prove it works and return the COMPLETE plan JSON.");
			return;
		}
		testInWorld(server, a, at, plan);
	}

	/** Places the plan instantly in front of the start position, runs its tests, then puts the area back. */
	private static void testInWorld(MinecraftServer server, Active a, Attempt at, BuildPlan plan) {
		ServerPlayer player = server.getPlayerList().getPlayer(a.playerId);
		if (player == null) {
			finish(server, "the player left");
			return;
		}
		BenchData.Start s = BenchData.start();
		ServerLevel level = player.level();
		BlockPos feet = s == null ? player.blockPosition() : BlockPos.containing(s.x(), s.y(), s.z());
		Direction facing = s == null ? player.getDirection() : Direction.fromYRot(s.yaw());
		PlanTransform tf = PlanTransform.inFrontOf(plan, feet, facing, a.cfg.buildDistance);
		BuildJob job = new BuildJob(plan, tf, true);
		int guard = job.totalSteps() * 3 + 10;
		BuildJob.Step step;
		while ((step = job.next(level)) != null && guard-- > 0)
			job.place(level, step);
		job.settle(level);
		RedstoneTester.run(level, job, () -> active == a, report -> {
			BuildJob.restore(level, job.originals());
			at.testsPassed = report.passedCount();
			at.testsTotal = report.results().size();
			at.trace.tests(report.passedCount(), report.results().size(),
					report.results().stream().filter(r -> !r.passed()).map(RedstoneTester.TestResult::name).toList());
			if (report.allPassed())
				accept(server, a, at);
			else
				repairOrReject(server, a, at, report.forModel() + "\nFind the design error, explain the fix in \"design\" and return the COMPLETE corrected plan JSON.");
		});
	}

	private static void repairOrReject(MinecraftServer server, Active a, Attempt at, String feedback) {
		if (at.repairsLeft-- > 0) {
			at.trace.repair(at.testsTotal >= 0);
			compact(at.conversation);
			at.conversation.add(Message.user(feedback));
			ask(server, a, at);
		} else {
			at.trace.gaveUp(feedback);
			reject(server, a, at, at.testsTotal >= 0 ? "tests_failed" : "invalid");
		}
	}

	/** Same as Jen: keep the system prompt, the request and the latest exchange. */
	private static void compact(List<Message> c) {
		if (c.size() <= 4)
			return;
		List<Message> keep = new ArrayList<>(List.of(c.get(0), c.get(1), c.get(c.size() - 2), c.get(c.size() - 1)));
		c.clear();
		c.addAll(keep);
	}

	// ------------------------------------------------------------------ output

	private static void accept(MinecraftServer server, Active a, Attempt at) {
		BuildPlan plan = at.plan;
		JsonArray messages = new JsonArray();
		messages.add(msg("system", AIBuilderConfig.systemPrompt()));
		messages.add(msg("user", BuilderManager.buildRequest(at.prompt.text())));
		messages.add(msg("assistant", plan.json.replaceAll("\\s*\\n\\s*", "")));
		JsonObject line = new JsonObject();
		line.add("messages", messages);
		JsonObject meta = meta(a, at);
		meta.addProperty("name", plan.name);
		meta.addProperty("blocks", plan.blocks.size());
		meta.addProperty("redstone", plan.isRedstone());
		if (at.testsTotal >= 0) {
			meta.addProperty("tests_passed", at.testsPassed);
			meta.addProperty("tests_total", at.testsTotal);
		}
		line.add("meta", meta);
		append("distill_accepted.jsonl", line);
		// voxel sample next to the chat example (roadmap Phase A); redstone stays with library modules
		if (!at.prompt.tier().equals("redstone") && !VoxelExporter.hasCircuit(plan)) {
			try {
				VoxelExporter.export(plan, new VoxelExporter.Cond(at.prompt.text(), at.prompt.tier(), java.util.List.of(), "distill:" + a.teacher.model),
						at.prompt.id(), "distill.jsonl");
			} catch (IOException | RuntimeException e) {
				AibuilderMod.LOGGER.warn("[AIBuilder] voxel export of {} failed", at.prompt.id(), e);
			}
		}
		a.accepted++;
		progress(server, a);
	}

	private static void reject(MinecraftServer server, Active a, Attempt at, @Nullable String reason) {
		JsonObject line = meta(a, at);
		line.addProperty("prompt", at.prompt.text());
		line.addProperty("reason", reason == null ? "unknown" : reason);
		line.addProperty("remaining_errors", at.trace.remainingErrors == null ? at.trace.failureDetail : at.trace.remainingErrors);
		append("distill_rejected.jsonl", line);
		a.rejected++;
		progress(server, a);
	}

	private static JsonObject meta(Active a, Attempt at) {
		JsonObject m = new JsonObject();
		m.addProperty("id", at.prompt.id());
		m.addProperty("tier", at.prompt.tier());
		m.addProperty("teacher", at.trace.modelsReported.isEmpty() ? a.teacher.model : String.join("|", at.trace.modelsReported));
		m.addProperty("first_pass_valid", Boolean.TRUE.equals(at.trace.firstPassValid()));
		m.addProperty("repair_rounds", at.trace.repairRounds);
		m.addProperty("test_repair_rounds", at.trace.testRepairRounds);
		m.addProperty("error_types", at.trace.errorTypesString());
		m.addProperty("calls", at.trace.calls);
		m.addProperty("latency_s", at.trace.latencyMs / 1000.0);
		if (at.trace.tokensIn >= 0)
			m.addProperty("tokens_in", at.trace.tokensIn);
		if (at.trace.tokensOut >= 0)
			m.addProperty("tokens_out", at.trace.tokensOut);
		m.addProperty("seed", a.cfg.seed);
		m.addProperty("time", Instant.now().toString());
		return m;
	}

	private static void progress(MinecraftServer server, Active a) {
		int n = a.accepted + a.rejected;
		if (n % 10 == 0 || a.queue.isEmpty())
			tell(server, a, n + "/" + a.total + " prompts done: " + a.accepted + " accepted, " + a.rejected + " rejected.");
		AibuilderMod.queueServerWork(2, () -> next(server));
	}

	private static void finish(MinecraftServer server, @Nullable String why) {
		Active a = active;
		active = null;
		AIBuilderConfig.clearOverride();
		if (a != null)
			tell(server, a, "Data generation " + (why == null ? "finished" : "ended: " + why) + ". " + a.accepted + " accepted, " + a.rejected + " rejected. Files in " + dir());
	}

	private static void tell(MinecraftServer server, Active a, String msg) {
		AibuilderMod.LOGGER.info("[AIBuilder] [train] {}", msg);
		ServerPlayer p = server.getPlayerList().getPlayer(a.playerId);
		if (p != null)
			p.sendSystemMessage(Component.literal("[Train] " + msg).withStyle(ChatFormatting.GOLD));
	}

	// ------------------------------------------------------------------ files

	private static List<Prompt> prompts() throws IOException {
		Path f = dir().resolve("prompts.jsonl");
		if (!Files.exists(f))
			throw new IOException("Missing " + f + ": one JSON object per line, {\"id\", \"tier\", \"prompt\"}");
		List<Prompt> out = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		int lineNo = 0;
		for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
			lineNo++;
			if (line.isBlank())
				continue;
			JsonObject o;
			try {
				o = JsonParser.parseString(line).getAsJsonObject();
			} catch (Exception e) {
				throw new IOException(f.getFileName() + " line " + lineNo + " is not a JSON object");
			}
			String id = str(o, "id"), prompt = str(o, "prompt");
			if (id.isBlank() || prompt.isBlank())
				throw new IOException(f.getFileName() + " line " + lineNo + " needs \"id\" and \"prompt\"");
			if (!ids.add(id))
				throw new IOException(f.getFileName() + ": id " + id + " is used twice");
			out.add(new Prompt(id, str(o, "tier").toLowerCase(java.util.Locale.ROOT), prompt));
		}
		return out;
	}

	private static Set<String> doneIds() {
		Set<String> done = new HashSet<>();
		for (String file : List.of("distill_accepted.jsonl", "distill_rejected.jsonl")) {
			Path f = dir().resolve(file);
			if (!Files.exists(f))
				continue;
			try {
				for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
					if (line.isBlank())
						continue;
					JsonObject o = JsonParser.parseString(line).getAsJsonObject();
					JsonObject m = o.has("meta") ? o.getAsJsonObject("meta") : o;
					if (m.has("id"))
						done.add(m.get("id").getAsString());
				}
			} catch (Exception e) {
				AibuilderMod.LOGGER.warn("[AIBuilder] could not read {}", f, e);
			}
		}
		return done;
	}

	private static long countLines(String file) {
		try {
			Path f = dir().resolve(file);
			return Files.exists(f) ? Files.readAllLines(f, StandardCharsets.UTF_8).stream().filter(l -> !l.isBlank()).count() : 0;
		} catch (IOException e) {
			return 0;
		}
	}

	private static String str(JsonObject o, String k) {
		JsonElement e = o.get(k);
		return e != null && e.isJsonPrimitive() ? e.getAsString().trim() : "";
	}

	private static JsonObject msg(String role, String content) {
		JsonObject o = new JsonObject();
		o.addProperty("role", role);
		o.addProperty("content", content);
		return o;
	}

	private static synchronized void append(String file, JsonObject line) {
		try {
			Path out = dir().resolve(file);
			Files.createDirectories(out.getParent());
			Files.writeString(out, line + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Could not write {}", file, e);
		}
	}
}
