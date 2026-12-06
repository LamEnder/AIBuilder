package net.mcreator.aibuilder.builder.bench;

import net.minecraft.ChatFormatting;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.builder.talk.TalkManager;
import net.mcreator.aibuilder.entity.JenEntity;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Benchmark harness (bench v2): runs one condition of one experiment unattended.
 * For every task x repeat, in a fixed random order: put the player at the fixed start position, set the
 * condition's switches and the run's seed (in memory only, aibuilder.json is never written), send the request
 * to Jen (one planner call, then library / compiler / generator), wait until she is idle again, write the run
 * record, save the computed plan, and undo the build.
 * Utterance experiments send each utterance straight to the talk manager without acting on it.
 * Runs that hit an infrastructure failure are flagged and repeated once.
 */
public final class BenchmarkHarness {
	/** The seed of a run is SEED_BASE + repeat, so the same repeat gets the same seed under every condition. */
	public static final long SEED_BASE = 1000;
	/** Fixed seed for shuffling the run order. */
	private static final long ORDER_SEED = 20261109L;
	/** A build run that takes longer than this is cancelled and recorded as failure "run_timeout". */
	private static final int RUN_TIMEOUT_TICKS = 20 * 60 * 30;

	public enum Kind {
		BUILD, TALK
	}

	public record Experiment(String name, Kind kind, Set<String> tiers, Map<String, Consumer<AIBuilderConfig>> conditions) {
	}

	/**
	 * Bench v2 (the planner pipeline, 6 Dec 2026). S2 runRedstoneTests, S4 talkGameState. The study's experiments
	 * (exp1-exp3b with S1, S3 and S5) need the old pipeline and are kept on the tag study-v1.
	 */
	public static final Map<String, Experiment> EXPERIMENTS = new LinkedHashMap<>();

	static {
		Map<String, Consumer<AIBuilderConfig>> b = new LinkedHashMap<>();
		b.put("full", c -> switches(c, true, true));
		b.put("no-test", c -> switches(c, false, true));
		b.put("no-context", c -> switches(c, true, false));
		EXPERIMENTS.put("v2-build", new Experiment("v2-build", Kind.BUILD, Set.of("simple", "compound", "redstone"), b));
		Map<String, Consumer<AIBuilderConfig>> t = new LinkedHashMap<>();
		t.put("context-on", c -> switches(c, true, true));
		t.put("context-off", c -> switches(c, true, false));
		EXPERIMENTS.put("v2-talk", new Experiment("v2-talk", Kind.TALK, Set.of(), t));
	}

	private static void switches(AIBuilderConfig c, boolean s2, boolean s4) {
		c.runRedstoneTests = s2;
		c.talkGameState = s4;
	}

	private record Planned(BenchData.Item item, int repeat, int order, @Nullable String retryOf) {
	}

	private static final class Active {
		Experiment exp;
		String condition;
		String model;
		UUID playerId;
		BenchData.Start start;
		AIBuilderConfig base;
		final Deque<Planned> queue = new ArrayDeque<>();
		int total, done, failures, flagged;
		boolean stopping;
		@Nullable String current;
	}

	private static @Nullable Active active;

	private BenchmarkHarness() {
	}

	// ------------------------------------------------------------------ commands

	public static void setStart(ServerPlayer p, Consumer<String> say) {
		Direction facing = p.getDirection();
		BenchData.Start s = new BenchData.Start(p.level().dimension().identifier().toString(), p.getBlockX() + 0.5, p.getY(), p.getBlockZ() + 0.5, facing.toYRot());
		try {
			BenchData.saveStart(s);
			say.accept("Start position saved: " + s.dimension() + " " + p.getBlockX() + " " + (int) Math.floor(p.getY()) + " " + p.getBlockZ() + ", facing " + facing.getName()
					+ ". Every build run starts here.");
		} catch (IOException e) {
			say.accept("Could not save the start position: " + e.getMessage());
		}
	}

	/** Lists what the harness found: folder, task and utterance counts, start position, model. */
	public static void check(Consumer<String> say) {
		say.accept("Benchmark folder: " + BenchData.dir());
		try {
			List<BenchData.Item> t = BenchData.tasks();
			Map<String, Integer> byTier = new LinkedHashMap<>();
			t.forEach(i -> byTier.merge(i.tier(), 1, Integer::sum));
			say.accept("tasks.json: " + t.size() + " tasks " + byTier + " (planned: 10 simple, 10 compound, 10 redstone)");
		} catch (Exception e) {
			say.accept("tasks.json: " + e.getMessage());
		}
		try {
			List<BenchData.Item> u = BenchData.utterances();
			Map<String, Integer> byLabel = new LinkedHashMap<>();
			u.forEach(i -> byLabel.merge(i.label(), 1, Integer::sum));
			say.accept("utterances.csv: " + u.size() + " utterances " + byLabel);
		} catch (Exception e) {
			say.accept("utterances.csv: " + e.getMessage());
		}
		BenchData.Start s = BenchData.start();
		say.accept(s == null ? "Start position: not set (stand on the spot and use /aibuild bench setstart)" : "Start position: " + s);
		AIBuilderConfig cfg = AIBuilderConfig.file();
		say.accept("Model: " + (cfg.model.isBlank() ? "(whatever is loaded)" : cfg.model) + " @ " + cfg.baseUrl);
	}

	public static void status(Consumer<String> say) {
		Active a = active;
		if (a == null) {
			say.accept("No benchmark is running.");
			return;
		}
		say.accept(a.exp.name() + " / " + a.condition + " / " + a.model + ": " + a.done + " of " + a.total + " runs done, " + a.failures + " failed, " + a.flagged + " flagged"
				+ (a.current == null ? "" : ". Now: " + a.current) + (a.stopping ? " (stopping after this run)" : ""));
	}

	public static void stop(Consumer<String> say) {
		if (active == null) {
			say.accept("No benchmark is running.");
			return;
		}
		active.stopping = true;
		say.accept("The benchmark stops after the current run. Finished runs are kept; starting the same condition again resumes it.");
	}

	public static void start(ServerPlayer player, String experiment, String condition, int repeats, @Nullable String model, Consumer<String> say) {
		if (active != null) {
			say.accept("A benchmark is already running (" + active.exp.name() + " / " + active.condition + "). Use /aibuild bench stop first.");
			return;
		}
		Experiment exp = EXPERIMENTS.get(experiment.toLowerCase(Locale.ROOT));
		if (exp == null) {
			say.accept("Unknown experiment \"" + experiment + "\". Use one of " + EXPERIMENTS.keySet());
			return;
		}
		Consumer<AIBuilderConfig> apply = exp.conditions().get(condition.toLowerCase(Locale.ROOT));
		if (apply == null) {
			say.accept("Unknown condition \"" + condition + "\" for " + exp.name() + ". Use one of " + exp.conditions().keySet());
			return;
		}
		List<BenchData.Item> items;
		try {
			items = exp.kind() == Kind.BUILD ? BenchData.tasks().stream().filter(i -> exp.tiers().contains(i.tier())).toList()
					: BenchData.utterances();
		} catch (IOException e) {
			say.accept(e.getMessage());
			return;
		}
		if (items.isEmpty()) {
			say.accept("No " + (exp.kind() == Kind.BUILD ? "tasks with tier " + exp.tiers() : "utterances") + " found.");
			return;
		}
		BenchData.Start s = BenchData.start();
		if (s == null) {
			say.accept("Set the fixed start position first: stand on the spot, face the build direction, then /aibuild bench setstart.");
			return;
		}
		if (BuilderManager.findOwnedJen(player) == null) {
			say.accept("Jen must be near you and working for you before the benchmark starts.");
			return;
		}

		Active a = new Active();
		a.exp = exp;
		a.condition = condition.toLowerCase(Locale.ROOT);
		a.base = AIBuilderConfig.file().copy();
		if (model != null && !model.isBlank()) {
			a.base.model = model.trim();
			a.base.talkModel = "";
		}
		apply.accept(a.base);
		a.model = a.base.model.isBlank() ? "(loaded)" : a.base.model;
		a.playerId = player.getUUID();
		a.start = s;

		// all task x repeat pairs in a fixed random order, skipping runs already recorded (resume)
		Set<String> finished = BenchData.finished(exp.name(), a.condition, a.model);
		List<Planned> plan = new ArrayList<>();
		for (BenchData.Item it : items)
			for (int r = 1; r <= repeats; r++)
				plan.add(new Planned(it, r, 0, null));
		Collections.shuffle(plan, new Random(ORDER_SEED ^ (exp.name() + "/" + a.condition + "/" + a.model).hashCode()));
		for (int i = 0; i < plan.size(); i++) {
			Planned p = plan.get(i);
			if (!finished.contains(p.item().id() + "#" + p.repeat()))
				a.queue.add(new Planned(p.item(), p.repeat(), i + 1, null));
		}
		a.total = a.queue.size();
		if (a.total == 0) {
			say.accept("All " + plan.size() + " runs of " + exp.name() + " / " + a.condition + " / " + a.model + " are already recorded in " + BenchData.csvFile(exp.name()));
			return;
		}
		active = a;
		say.accept("Benchmark " + exp.name() + " / " + a.condition + " / model " + a.model + ": " + a.total + " runs" + (plan.size() > a.total ? " (" + (plan.size() - a.total)
				+ " already recorded, resuming)" : "") + ". Switches S2=" + a.base.runRedstoneTests + " S4=" + a.base.talkGameState + ". Records: " + BenchData.csvFile(exp.name()));
		MinecraftServer server = player.level().getServer();
		AibuilderMod.queueServerWork(1, () -> next(server));
	}

	public static boolean running() {
		return active != null;
	}

	/** Called when the server stops: drop the in-memory switches. */
	public static void reset() {
		active = null;
		AIBuilderConfig.clearOverride();
	}

	// ------------------------------------------------------------------ run loop (server thread)

	private static void next(MinecraftServer server) {
		Active a = active;
		if (a == null)
			return;
		ServerPlayer player = server.getPlayerList().getPlayer(a.playerId);
		if (player == null) {
			finish(server, "the player left");
			return;
		}
		if (a.stopping || a.queue.isEmpty()) {
			finish(server, a.stopping ? "stopped" : null);
			return;
		}
		Planned p = a.queue.poll();
		a.current = p.item().id() + " repeat " + p.repeat();
		// in-memory switches and seed for this run
		AIBuilderConfig cfg = a.base.copy();
		cfg.seed = SEED_BASE + p.repeat();
		AIBuilderConfig.setOverride(cfg);

		if (a.exp.kind() == Kind.TALK) {
			AibuilderMod.queueServerWork(2, () -> runTalk(server, a, p, cfg));
			return;
		}
		// same position and facing for every build; then Jen comes over
		BenchData.Start s = a.start;
		server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(),
				String.format(Locale.ROOT, "execute in %s run tp %s %.3f %.3f %.3f %.1f 0", s.dimension(), player.getName().getString(), s.x(), s.y(), s.z(), s.yaw()));
		AibuilderMod.queueServerWork(10, () -> BuilderManager.callJen(player, () -> AibuilderMod.queueServerWork(20, () -> runBuild(server, a, p, cfg))));
	}

	private static String runId(Active a, Planned p) {
		return a.exp.name() + "-" + a.condition + "-" + p.item().id() + "-r" + p.repeat() + "-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
	}

	private static void runBuild(MinecraftServer server, Active a, Planned p, AIBuilderConfig cfg) {
		ServerPlayer player = server.getPlayerList().getPlayer(a.playerId);
		JenEntity jen = player == null ? null : BuilderManager.findOwnedJen(player);
		if (player == null || jen == null) {
			finish(server, "Jen or the player is gone");
			return;
		}
		BuilderManager.Session s = BuilderManager.session(jen);
		if (s.state() != BuilderManager.State.IDLE) {
			finish(server, "Jen was busy (" + s.state() + ") at the start of a run");
			return;
		}
		String runId = runId(a, p);
		RunTrace trace = new RunTrace(runId);
		String startedAt = LocalDateTime.now().toString();
		int undoBefore = s.undoDepth();
		s.setTrace(trace);
		BuilderManager.requestBuild(player, p.item().text());
		waitForBuild(server, a, p, cfg, s, trace, undoBefore, startedAt, 0);
	}

	private static void waitForBuild(MinecraftServer server, Active a, Planned p, AIBuilderConfig cfg, BuilderManager.Session s, RunTrace trace, int undoBefore, String startedAt, int waited) {
		AibuilderMod.queueServerWork(20, () -> {
			ServerPlayer player = server.getPlayerList().getPlayer(a.playerId);
			boolean idle = s.state() == BuilderManager.State.IDLE;
			if (!idle && waited + 20 < RUN_TIMEOUT_TICKS && player != null) {
				waitForBuild(server, a, p, cfg, s, trace, undoBefore, startedAt, waited + 20);
				return;
			}
			if (!idle) {
				trace.failure = player == null ? "harness" : "run_timeout";
				trace.failureDetail = player == null ? "player left during the run" : "no result after " + RUN_TIMEOUT_TICKS / 20 + " s";
				if (player != null)
					BuilderManager.cancel(player);
			}
			s.setTrace(null);
			if (trace.calls == 0 && trace.failure == null) {
				trace.failure = "harness";
				trace.failureDetail = "the request never reached the model";
			}
			String planFile = null;
			if (trace.finalPlanJson != null) {
				try {
					BenchData.savePlan(trace.runId, trace.finalPlanJson);
					planFile = "plans/" + trace.runId + ".json";
				} catch (IOException e) {
					AibuilderMod.LOGGER.warn("[AIBuilder] could not save plan of {}", trace.runId, e);
				}
			}
			Map<String, Object> r = common(a, p, cfg, trace, startedAt);
			r.put("planner_valid", BenchData.b(trace.plannerValid));
			r.put("action_pred", trace.actionPred);
			r.put("action_true", "build");
			r.put("spec_present", trace.plannerValid == null ? null : trace.specJson != null ? 1 : 0);
			r.put("spec_json", trace.specJson);
			r.put("route", trace.route);
			r.put("plan_valid", BenchData.b(trace.planValid));
			r.put("problems", trace.problems);
			r.put("error_types", trace.errorTypesString());
			r.put("build_completed", trace.buildCompleted ? 1 : 0);
			r.put("blocks_placed", trace.blocksPlaced < 0 ? null : trace.blocksPlaced);
			if (trace.selfTestsTotal >= 0) {
				r.put("self_tests_passed", BenchData.b(trace.selfTestsPassed));
				r.put("self_tests_passed_count", trace.selfTestsPassedCount);
				r.put("self_tests_total", trace.selfTestsTotal);
			}
			r.put("generate_s", trace.generateMs < 0 ? null : String.format(Locale.ROOT, "%.3f", trace.generateMs / 1000.0));
			r.put("time_to_build_s", trace.timeToBuildS < 0 ? null : String.format(Locale.ROOT, "%.1f", trace.timeToBuildS));
			r.put("plan_file", planFile);
			record(server, a, p, trace, r);
			// remove only what this run built
			if (player != null) {
				int guard = 5;
				while (s.undoDepth() > undoBefore && guard-- > 0)
					BuilderManager.undo(player);
			}
			AibuilderMod.queueServerWork(40, () -> next(server));
		});
	}

	private static void runTalk(MinecraftServer server, Active a, Planned p, AIBuilderConfig cfg) {
		ServerPlayer player = server.getPlayerList().getPlayer(a.playerId);
		JenEntity jen = player == null ? null : BuilderManager.findOwnedJen(player);
		if (player == null || jen == null) {
			finish(server, "Jen or the player is gone");
			return;
		}
		String runId = runId(a, p);
		RunTrace trace = new RunTrace(runId);
		String startedAt = LocalDateTime.now().toString();
		TalkManager.evaluate(player, jen, p.item().text(), runId).whenComplete((ev, err) -> server.execute(() -> {
			Map<String, Object> r = BenchData.row();
			r.put("action_true", p.item().label());
			if (err != null) {
				trace.callFailed(err.getCause() != null ? err.getCause() : err);
				// no reply: recorded as a failure of the run; the fallback action is none
				r.put("planner_valid", 0);
				r.put("action_pred", "none");
			} else {
				trace.call(ev.call());
				r.put("planner_valid", ev.formatValid() ? 1 : 0);
				r.put("action_pred", ev.actionPred());
				r.put("action_lenient", ev.actionLenient());
				if (!ev.formatValid())
					trace.countError("format_invalid");
				if (!ev.actionPred().equals(p.item().label()))
					trace.countError("wrong_action");
			}
			r.putAll(common(a, p, cfg, trace, startedAt));
			r.put("error_types", trace.errorTypesString());
			record(server, a, p, trace, r);
			AibuilderMod.queueServerWork(2, () -> next(server));
		}));
	}

	/** Fields every run record has. */
	private static Map<String, Object> common(Active a, Planned p, AIBuilderConfig cfg, RunTrace t, String startedAt) {
		Map<String, Object> r = BenchData.row();
		r.put("run_id", t.runId);
		r.put("experiment", a.exp.name());
		r.put("task_id", p.item().id());
		r.put("tier", p.item().tier());
		r.put("model", t.modelsReported.isEmpty() ? a.model : String.join("|", t.modelsReported));
		r.put("model_requested", a.model);
		r.put("condition", a.condition);
		r.put("repeat", p.repeat());
		r.put("seed", cfg.seed);
		r.put("order_index", p.order());
		r.put("planner_latency_s", t.plannerLatencyMs >= 0 ? String.format(Locale.ROOT, "%.3f", t.plannerLatencyMs / 1000.0)
				: a.exp.kind() == Kind.TALK && t.calls > 0 ? String.format(Locale.ROOT, "%.3f", t.latencyMs / 1000.0) : null);
		r.put("latency_s", t.calls == 0 ? null : String.format(Locale.ROOT, "%.3f", t.latencyMs / 1000.0));
		r.put("tokens_in", t.calls == 0 || t.tokensIn < 0 ? null : t.tokensIn);
		r.put("tokens_out", t.calls == 0 || t.tokensOut < 0 ? null : t.tokensOut);
		r.put("calls", t.calls);
		r.put("wall_s", String.format(Locale.ROOT, "%.1f", t.wallSeconds()));
		r.put("failure", t.failure);
		r.put("failure_detail", t.failureDetail);
		r.put("log_files", String.join(";", t.logFiles));
		r.put("started_at", startedAt);
		r.put("retry_of", p.retryOf());
		// functional_pass and fidelity_score are rated by the team later and stay empty here
		return r;
	}

	private static void record(MinecraftServer server, Active a, Planned p, RunTrace t, Map<String, Object> r) {
		boolean retry = t.infrastructureFailure && p.retryOf() == null;
		if (t.infrastructureFailure) {
			r.put("flagged", 1);
			r.put("flag_reason", "infrastructure: " + t.failureDetail);
			a.flagged++;
		} else
			r.put("flagged", 0);
		if (t.failure != null)
			a.failures++;
		try {
			BenchData.append(a.exp.name(), r);
		} catch (IOException e) {
			AibuilderMod.LOGGER.error("[AIBuilder] could not write the run record of {}", t.runId, e);
			tell(server, a, "Could not write the run record: " + e.getMessage() + ". Stopping.");
			a.stopping = true;
		}
		a.done++;
		if (retry) {
			a.queue.addFirst(new Planned(p.item(), p.repeat(), p.order(), t.runId)); // repeated once
			a.total++;
		}
		if (a.done % 10 == 0 || a.queue.isEmpty())
			tell(server, a, a.done + "/" + a.total + " runs done (" + a.failures + " failed, " + a.flagged + " flagged).");
	}

	private static void finish(MinecraftServer server, @Nullable String why) {
		Active a = active;
		active = null;
		AIBuilderConfig.clearOverride();
		if (a == null)
			return;
		tell(server, a, "Benchmark " + a.exp.name() + " / " + a.condition + " / " + a.model + (why == null ? " finished" : " ended: " + why) + ". " + a.done + " runs recorded ("
				+ a.failures + " failed, " + a.flagged + " flagged) in " + BenchData.csvFile(a.exp.name()));
	}

	private static void tell(MinecraftServer server, Active a, String msg) {
		AibuilderMod.LOGGER.info("[AIBuilder] [bench] {}", msg);
		ServerPlayer p = server.getPlayerList().getPlayer(a.playerId);
		if (p != null)
			p.sendSystemMessage(Component.literal("[Bench] " + msg).withStyle(ChatFormatting.AQUA));
	}
}
