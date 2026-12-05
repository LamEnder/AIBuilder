package net.mcreator.aibuilder.builder;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.llm.LlmClient;
import net.mcreator.aibuilder.builder.llm.LlmClient.Message;
import net.mcreator.aibuilder.builder.llm.ModelStatus;
import net.mcreator.aibuilder.builder.plan.BuildPlan;
import net.mcreator.aibuilder.builder.plan.PlanParser;
import net.mcreator.aibuilder.builder.plan.PlanTransform;
import net.mcreator.aibuilder.builder.plan.PlanValidator;
import net.mcreator.aibuilder.builder.talk.TalkManager;
import net.mcreator.aibuilder.builder.bench.RunTrace;
import net.mcreator.aibuilder.builder.library.BlueprintLibrary;
import net.mcreator.aibuilder.builder.library.TrainingData;
import net.mcreator.aibuilder.entity.JenEntity;
import net.mcreator.aibuilder.init.AibuilderModEntities;

import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The design loop: prompt -> model -> parse/validate (-> repair) -> Jen builds -> redstone tests (-> repair + rebuild).
 * One {@link Session} per Jen. Everything here runs on the server thread except the HTTP call.
 */
public final class BuilderManager {
	public enum State {
		IDLE, THINKING, BUILDING, TESTING
	}

	public static final class Session {
		final UUID jenId;
		UUID ownerId;
		State state = State.IDLE;
		boolean follow = true;
		/** Bumped on cancel / new request so late model answers and test callbacks are ignored. */
		int generation = 0;
		@Nullable BuildJob job;
		@Nullable PlanTransform transform;
		@Nullable String originalPrompt;
		@Nullable BuildPlan lastPlan;
		List<Message> conversation = new ArrayList<>();
		int repairsLeft;
		/** The next accepted plan replaces the structure that is currently in the world (edit / test repair). */
		boolean rebuildPending;
		/** The current job is a library blueprint (no model involved). */
		@Nullable String blueprint;
		BlockPos anchorFeet = BlockPos.ZERO;
		net.minecraft.core.Direction anchorFacing = net.minecraft.core.Direction.NORTH;
		final Deque<LinkedHashMap<BlockPos, BlockState>> undo = new ArrayDeque<>();
		/** Benchmark measurement for the current run (null outside the harness). Observes only. */
		@Nullable RunTrace trace;

		Session(UUID jenId, UUID ownerId) {
			this.jenId = jenId;
			this.ownerId = ownerId;
		}

		public State state() {
			return state;
		}

		public boolean follow() {
			return follow;
		}

		public @Nullable BuildJob job() {
			return job;
		}

		public UUID ownerId() {
			return ownerId;
		}

		/** How many builds can be undone (the harness undoes only what its own run added). */
		public int undoDepth() {
			return undo.size();
		}

		public void setTrace(@Nullable RunTrace t) {
			trace = t;
		}
	}

	private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();
	private static final String OWNER_KEY = "aibuilder_owner";

	private BuilderManager() {
	}

	// ------------------------------------------------------------------ ownership

	public static Optional<UUID> ownerOf(JenEntity jen) {
		return jen.getPersistentData().getString(OWNER_KEY).flatMap(s -> {
			try {
				return Optional.of(UUID.fromString(s));
			} catch (IllegalArgumentException e) {
				return Optional.empty();
			}
		});
	}

	public static void setOwner(JenEntity jen, ServerPlayer player) {
		jen.getPersistentData().putString(OWNER_KEY, player.getUUID().toString());
		jen.setCustomName(Component.literal("Jen"));
		session(jen).ownerId = player.getUUID();
	}

	public static Session session(JenEntity jen) {
		return SESSIONS.computeIfAbsent(jen.getUUID(), id -> new Session(id, ownerOf(jen).orElse(null)));
	}

	public static @Nullable Session existingSession(JenEntity jen) {
		return SESSIONS.get(jen.getUUID());
	}

	/**
	 * Finds the player's Jen nearby, claims a free one, or summons one next to the player.
	 * With singleJen on, "summon" means calling THE Jen of this world over (loading her chunk if needed);
	 * in that case this returns null and runs {@code retry} once she has arrived.
	 */
	public static @Nullable JenEntity findOrSummonJen(ServerPlayer player, @Nullable Runnable retry) {
		ServerLevel level = player.level();
		List<JenEntity> nearby = level.getEntitiesOfClass(JenEntity.class, new AABB(player.blockPosition()).inflate(96), JenEntity::isAlive);
		nearby.sort(Comparator.comparingDouble(j -> j.distanceToSqr(player)));
		for (JenEntity j : nearby)
			if (ownerOf(j).map(player.getUUID()::equals).orElse(false))
				return j;
		for (JenEntity j : nearby)
			if (ownerOf(j).isEmpty()) {
				setOwner(j, player);
				return j;
			}
		MinecraftServer server = level.getServer();
		JenRegistry reg = JenRegistry.get(server);
		if (AIBuilderConfig.get().singleJen && reg.jenId() != null) {
			callJen(player, retry);
			return null;
		}
		JenEntity jen = AibuilderModEntities.JEN.get().spawn(level, player.blockPosition().relative(player.getDirection().getOpposite()), EntitySpawnReason.COMMAND);
		if (jen != null) {
			setOwner(jen, player);
			say(player, "Hi! I'm Jen, your builder. Tell me what to build.");
		}
		return jen;
	}

	/** Brings the world's single Jen to the player (any distance or dimension), then runs {@code then}. */
	public static void callJen(ServerPlayer player, @Nullable Runnable then) {
		MinecraftServer server = player.level().getServer();
		JenRegistry reg = JenRegistry.get(server);
		if (reg.jenId() == null) {
			JenEntity jen = findOrSummonJen(player, null);
			if (jen != null && then != null)
				then.run();
			return;
		}
		JenEntity jen = reg.findLoaded(server);
		if (jen != null) {
			arrive(player, jen, then);
			return;
		}
		// she is in an unloaded chunk: load it for a moment, then fetch her
		ServerLevel where = reg.level(server);
		if (where == null) {
			say(player, "I can't find the dimension I was last in (" + reg.dimension() + ").");
			return;
		}
		int cx = reg.lastPos().getX() >> 4, cz = reg.lastPos().getZ() >> 4;
		where.setChunkForced(cx, cz, true);
		player.sendSystemMessage(Component.literal("[AIBuilder] Calling Jen from " + reg.describeLocation() + "...").withStyle(ChatFormatting.GRAY));
		pollForJen(player, where, cx, cz, then, 10);
	}

	private static void pollForJen(ServerPlayer player, ServerLevel where, int cx, int cz, @Nullable Runnable then, int attemptsLeft) {
		AibuilderMod.queueServerWork(10, () -> {
			JenEntity jen = JenRegistry.get(where.getServer()).findLoaded(where.getServer());
			if (jen == null && attemptsLeft > 0) {
				pollForJen(player, where, cx, cz, then, attemptsLeft - 1);
				return;
			}
			where.setChunkForced(cx, cz, false);
			if (jen == null) {
				JenRegistry reg = JenRegistry.get(where.getServer());
				reg.clear(); // she is not where we remembered: free the slot so a new Jen can be summoned
				player.sendSystemMessage(Component.literal("[AIBuilder] Jen was not found at her last known position, so a new one can be spawned now.").withStyle(ChatFormatting.YELLOW));
				if (then != null)
					then.run();
				return;
			}
			arrive(player, jen, then);
		});
	}

	private static void arrive(ServerPlayer player, JenEntity jen, @Nullable Runnable then) {
		Optional<UUID> owner = ownerOf(jen);
		if (owner.isPresent() && !owner.get().equals(player.getUUID())) {
			ServerPlayer other = player.level().getServer().getPlayerList().getPlayer(owner.get());
			say(player, "Sorry, I'm building for " + (other != null ? other.getName().getString() : "someone else") + ".");
			return;
		}
		BlockPos spot = player.blockPosition().relative(player.getDirection().getOpposite());
		if (jen.level() == player.level())
			jen.teleportTo(spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5);
		else
			jen = (JenEntity) jen.teleport(new net.minecraft.world.level.portal.TeleportTransition(player.level(), net.minecraft.world.phys.Vec3.atBottomCenterOf(spot),
					net.minecraft.world.phys.Vec3.ZERO, jen.getYRot(), jen.getXRot(), net.minecraft.world.level.portal.TeleportTransition.DO_NOTHING));
		if (jen == null)
			return;
		jen.getNavigation().stop();
		if (owner.isEmpty())
			setOwner(jen, player);
		if (then != null)
			then.run();
		else
			say(player, "I'm here!");
	}

	// ------------------------------------------------------------------ requests

	public static void requestBuild(ServerPlayer player, String prompt) {
		JenEntity jen = findOrSummonJen(player, () -> requestBuild(player, prompt));
		if (jen == null)
			return; // she is on her way (or the reason was told to the player)
		Session s = session(jen);
		if (s.state != State.IDLE) {
			say(player, "I'm busy (" + s.state.name().toLowerCase() + "). Say \"jen stop\" or use /aibuild cancel first.");
			return;
		}
		if (ModelStatus.fallbackActive()) {
			sayOffline(player, prompt);
			return;
		}
		AIBuilderConfig cfg = AIBuilderConfig.get();
		s.generation++;
		s.rebuildPending = false;
		s.originalPrompt = prompt;
		s.transform = null;
		s.anchorFeet = player.blockPosition();
		s.anchorFacing = player.getDirection();
		s.repairsLeft = cfg.maxRepairAttempts;
		s.conversation = new ArrayList<>();
		s.conversation.add(Message.system(AIBuilderConfig.systemPrompt() + net.mcreator.aibuilder.builder.gen.GeneratedBuild.promptSection()));
		s.conversation.add(Message.user(buildRequest(prompt)));
		s.blueprint = null;
		say(player, "Designing \"" + prompt + "\"...");
		ask(player.level().getServer(), jen, s);
	}

	/** Model offline: say so, and offer what can be built without it (library designs, best matches first). */
	static void sayOffline(ServerPlayer player, String prompt) {
		List<BlueprintLibrary.Entry> matches = BlueprintLibrary.search(prompt, 5);
		List<BlueprintLibrary.Entry> offer = matches.isEmpty() ? BlueprintLibrary.all().stream().limit(8).toList() : matches;
		String designs = offer.stream().map(e -> e.name).collect(java.util.stream.Collectors.joining(", "));
		say(player, "I can't design \"" + LlmClient.truncate(prompt, 60) + "\" without my model, and it's offline right now. "
				+ (designs.isEmpty() ? "My library is empty, so I can't build anything new until it's back."
						: "From my library I can build " + (matches.isEmpty() ? "" : "(closest first) ") + designs + ". Use /aibuild library build <name>."));
	}

	/** The user message of a build request, exactly as the model sees it (also used to make training data). */
	public static String buildRequest(String prompt) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		return "Build this: " + prompt + "\n\nLimits: at most " + cfg.maxSize + " blocks along any axis and " + cfg.maxBlocks
				+ " block placements in total. Answer with the JSON plan only." + BlueprintLibrary.promptSection(prompt);
	}

	/**
	 * Builds plan JSON whose design comes from the voxel generator (talk builds with a spec, /aibuild generate). Needs no plan model,
	 * so it also works while the model is offline. Generation runs off the server thread; then the plan goes through the normal
	 * parse/validate/build path. Later edits go to the plan model with this plan JSON (the generate op keeps its seed).
	 */
	public static void buildGenerated(ServerPlayer player, String description, String planJson) {
		buildComputed(player, description, planJson, "Imagining \"" + LlmClient.truncate(description, 80) + "\"...");
	}

	/**
	 * Builds plan JSON that was computed without the plan model (voxel generator, redstone compiler). Generate ops run off the
	 * server thread first; tests in the plan run as usual. No repair: problems are reported.
	 */
	public static void buildComputed(ServerPlayer player, String description, String planJson, String saying) {
		JenEntity jen = findOrSummonJen(player, () -> buildComputed(player, description, planJson, saying));
		if (jen == null)
			return;
		Session s = session(jen);
		if (s.state != State.IDLE) {
			say(player, "I'm busy (" + s.state.name().toLowerCase() + "). Say \"jen stop\" or use /aibuild cancel first.");
			return;
		}
		s.generation++;
		int gen = s.generation;
		s.rebuildPending = false;
		s.originalPrompt = description;
		s.transform = null;
		s.anchorFeet = player.blockPosition();
		s.anchorFacing = player.getDirection();
		s.repairsLeft = 0; // nothing to repair with: problems are reported instead
		s.conversation = new ArrayList<>();
		s.conversation.add(Message.system(AIBuilderConfig.systemPrompt() + net.mcreator.aibuilder.builder.gen.GeneratedBuild.promptSection()));
		s.conversation.add(Message.user(buildRequest(description)));
		s.blueprint = null;
		s.state = State.THINKING;
		say(player, saying);
		MinecraftServer server = player.level().getServer();
		java.util.concurrent.CompletableFuture.runAsync(() -> net.mcreator.aibuilder.builder.gen.VoxelGenerator.warm(planJson))
				.whenComplete((v, err) -> server.execute(() -> {
					if (s.generation != gen)
						return;
					handleAnswer(server, jen, s, planJson);
				}));
	}

	/** Builds a library design exactly as stored (no model), then runs its tests if it has any. */
	public static void buildBlueprint(ServerPlayer player, String name, String rotate) {
		BlueprintLibrary.Entry entry = BlueprintLibrary.get(name);
		if (entry == null) {
			say(player, "I don't know a design called \"" + name + "\". Try /aibuild library list.");
			return;
		}
		BuildPlan plan;
		try {
			plan = entry.plan();
		} catch (java.io.IOException e) {
			say(player, e.getMessage());
			return;
		}
		JenEntity jen = findOrSummonJen(player, () -> buildBlueprint(player, name, rotate));
		if (jen == null)
			return;
		Session s = session(jen);
		if (s.state != State.IDLE) {
			say(player, "I'm busy (" + s.state.name().toLowerCase() + "). Say \"jen stop\" first.");
			return;
		}
		s.generation++;
		s.rebuildPending = false;
		s.blueprint = entry.name;
		s.originalPrompt = entry.description;
		s.repairsLeft = 0;
		s.conversation = new ArrayList<>();
		s.anchorFeet = player.blockPosition();
		s.anchorFacing = player.getDirection();
		// no rotation given: use the design's own default (its .meta.json "rotate"), so its front faces the player
		net.minecraft.world.level.block.Rotation extra = net.mcreator.aibuilder.builder.plan.PlanTransform.parseRotation(rotate != null ? rotate : entry.rotate);
		s.transform = PlanTransform.inFrontOf(plan, s.anchorFeet, s.anchorFacing, AIBuilderConfig.get().buildDistance, extra);
		s.lastPlan = plan;
		s.job = new BuildJob(plan, s.transform, AIBuilderConfig.get().clearBoundingBox);
		s.state = State.BUILDING;
		s.follow = true;
		say(player, "Building \"" + entry.name + "\" from my library (" + plan.sizeX() + "x" + plan.sizeY() + "x" + plan.sizeZ() + ", " + plan.blocks.size() + " blocks"
				+ (plan.tests.isEmpty() ? "" : ", " + plan.tests.size() + " tests") + ").");
		for (String w : entry.warnings)
			say(player, "Note: " + w);
	}

	/** Records the behaviour of the library design Jen built last, so it becomes verified. */
	public static void recordLastBlueprint(ServerPlayer player) {
		JenEntity jen = findOwnedJen(player);
		Session s = jen == null ? null : existingSession(jen);
		if (s == null || s.job == null || s.blueprint == null || s.state != State.IDLE) {
			say(player, "First build a library design with /aibuild library build <name> and let me finish it.");
			return;
		}
		BlueprintLibrary.Entry entry = BlueprintLibrary.get(s.blueprint);
		if (entry == null) {
			say(player, "That design is no longer in the library.");
			return;
		}
		net.mcreator.aibuilder.builder.library.BlueprintRecorder.recordBuilt(player.level(), entry, s.job, msg -> say(player, msg));
	}

	private static void markVerified(String blueprint) {
		BlueprintLibrary.Entry e = BlueprintLibrary.get(blueprint);
		if (e != null && !e.verified) {
			e.verified = true;
			try {
				BlueprintLibrary.saveMeta(e);
			} catch (java.io.IOException ignored) {
			}
		}
	}

	public static void requestEdit(ServerPlayer player, String instruction) {
		JenEntity jen = findOrSummonJen(player, () -> requestEdit(player, instruction));
		if (jen == null)
			return;
		Session s = session(jen);
		if (s.state != State.IDLE) {
			say(player, "I'm busy (" + s.state.name().toLowerCase() + "). Say \"jen stop\" first.");
			return;
		}
		if (s.lastPlan == null || s.transform == null) {
			say(player, "There is nothing to edit yet. Ask me to build something first.");
			return;
		}
		if (ModelStatus.fallbackActive()) {
			say(player, "I can't change designs without my model, and it's offline right now (" + ModelStatus.describe() + "). Ask me again once it's back.");
			return;
		}
		s.generation++;
		s.rebuildPending = true;
		s.repairsLeft = AIBuilderConfig.get().maxRepairAttempts;
		if (s.conversation.isEmpty()) {
			s.conversation.add(Message.system(AIBuilderConfig.systemPrompt() + net.mcreator.aibuilder.builder.gen.GeneratedBuild.promptSection()));
			s.conversation.add(Message.user("Build this: " + s.originalPrompt));
			s.conversation.add(Message.assistant(s.lastPlan.json));
		}
		compact(s.conversation);
		s.conversation.add(Message.user("Change the current structure: " + instruction
				+ "\n\nKeep the same coordinate origin so unchanged parts stay in place. Return the COMPLETE updated plan JSON."));
		say(player, "Reworking it: \"" + instruction + "\"...");
		ask(player.level().getServer(), jen, s);
	}

	private static void ask(MinecraftServer server, JenEntity jen, Session s) {
		s.state = State.THINKING;
		int gen = s.generation;
		List<Message> msgs = List.copyOf(s.conversation);
		RunTrace trace = s.trace;
		LlmClient.complete(msgs, LlmClient.Options.forBuilding().withTag(trace == null ? null : trace.runId)).whenComplete((call, err) -> {
			// run any voxel-generator ops here, off the server thread; parsing below then uses the cached result
			if (err == null && call != null && AIBuilderConfig.get().useGenerator)
				net.mcreator.aibuilder.builder.gen.VoxelGenerator.warm(call.text());
			server.execute(() -> {
				if (s.generation != gen)
					return; // cancelled meanwhile
				ServerPlayer owner = owner(server, s);
				if (err != null) {
					s.state = State.IDLE;
					Throwable cause = err.getCause() != null ? err.getCause() : err;
					ModelStatus.reportFailure(server, cause);
					if (trace != null)
						trace.callFailed(cause);
					AibuilderMod.LOGGER.warn("[AIBuilder] model request failed", cause);
					say(owner, "I couldn't reach the model: " + LlmClient.truncate(String.valueOf(cause.getMessage()), 300)
							+ "  (is the LM Studio server running with a model loaded? See config/aibuilder/aibuilder.json, then /aibuild reload)");
					return;
				}
				ModelStatus.reportSuccess(server);
				if (trace != null)
					trace.call(call);
				handleAnswer(server, jen, s, call.text());
			});
		});
	}

	private static void handleAnswer(MinecraftServer server, JenEntity jen, Session s, String answer) {
		ServerPlayer owner = owner(server, s);
		s.conversation.add(Message.assistant(answer));
		BuildPlan plan;
		List<String> warnings = List.of();
		try {
			plan = PlanParser.parse(LlmClient.extractJson(answer));
			PlanValidator.Result v = PlanValidator.validate(plan);
			if (!v.ok())
				throw new PlanParser.PlanException(v.errors());
			warnings = v.warnings();
		} catch (PlanParser.PlanException e) {
			if (s.trace != null)
				s.trace.planInvalid(e.problems);
			repairOrGiveUp(server, jen, s, "Your plan has these problems:\n- " + String.join("\n- ", e.problems)
					+ "\nFix every problem and return the COMPLETE corrected plan JSON.", e.problems.size() + " problem(s) in the plan, e.g. " + e.problems.get(0));
			return;
		} catch (LlmClient.LlmException e) {
			if (s.trace != null)
				s.trace.planInvalid(List.of(String.valueOf(e.getMessage())));
			repairOrGiveUp(server, jen, s, "Your answer was not a JSON object. Answer with the plan JSON only.", e.getMessage());
			return;
		}
		if (s.trace != null)
			s.trace.planValid(plan.json);

		ServerLevel level = (ServerLevel) jen.level();
		// edits and repairs keep the previous origin so the structure does not jump around
		if (s.transform == null)
			s.transform = PlanTransform.inFrontOf(plan, s.anchorFeet, s.anchorFacing, AIBuilderConfig.get().buildDistance);
		if (s.rebuildPending && !s.undo.isEmpty()) {
			// replacing the previous version of this structure: restore the ground first
			BuildJob.restore(level, s.undo.pop());
		}
		s.rebuildPending = false;
		s.lastPlan = plan;
		s.job = new BuildJob(plan, s.transform, AIBuilderConfig.get().clearBoundingBox);
		s.state = State.BUILDING;
		s.follow = true;
		say(owner, "Building \"" + plan.name + "\" (" + plan.sizeX() + "x" + plan.sizeY() + "x" + plan.sizeZ() + ", " + plan.blocks.size() + " blocks"
				+ (plan.tests.isEmpty() ? "" : ", " + plan.tests.size() + " redstone tests") + ").");
		for (String w : warnings)
			say(owner, "Note: " + w);
	}

	private static void repairOrGiveUp(MinecraftServer server, JenEntity jen, Session s, String feedback, String shortReason) {
		repairOrGiveUp(server, jen, s, feedback, shortReason, false);
	}

	private static void repairOrGiveUp(MinecraftServer server, JenEntity jen, Session s, String feedback, String shortReason, boolean afterTests) {
		ServerPlayer owner = owner(server, s);
		if (s.repairsLeft-- > 0) {
			if (s.trace != null)
				s.trace.repair(afterTests);
			say(owner, "Fixing my design: " + LlmClient.truncate(shortReason, 160));
			compact(s.conversation);
			s.conversation.add(Message.user(feedback));
			ask(server, jen, s);
		} else {
			// measurement: keep the full list of problems that were left when repair ran out
			AibuilderMod.LOGGER.warn("[AIBuilder] Repair attempts used up{}. Remaining problems:\n{}", s.trace == null ? "" : " (run " + s.trace.runId + ")", feedback);
			if (s.trace != null)
				s.trace.gaveUp(feedback);
			s.state = State.IDLE;
			TalkManager.note(s.jenId, "Could not design a valid plan: " + LlmClient.truncate(shortReason, 120));
			say(owner, "Sorry, I couldn't make a working plan: " + LlmClient.truncate(shortReason, 240));
		}
	}

	/** Keeps the system prompt, the original request and the latest request/answer pair, so long repair chains fit small context windows. */
	private static void compact(List<Message> c) {
		if (c.size() <= 4)
			return;
		List<Message> keep = new ArrayList<>(List.of(c.get(0), c.get(1), c.get(c.size() - 2), c.get(c.size() - 1)));
		c.clear();
		c.addAll(keep);
	}

	// ------------------------------------------------------------------ building callbacks (from JenBuildGoal)

	public static void onJobFinished(JenEntity jen, Session s) {
		MinecraftServer server = jen.level().getServer();
		BuildJob job = s.job;
		if (job == null || server == null)
			return;
		job.settle((ServerLevel) jen.level());
		if (s.trace != null)
			s.trace.buildFinished(job.placedCount());
		s.undo.push(job.originals());
		while (s.undo.size() > 10)
			s.undo.removeLast();
		ServerPlayer owner = owner(server, s);
		if (job.plan.tests.isEmpty() || !AIBuilderConfig.get().runRedstoneTests) {
			s.state = State.IDLE;
			s.rebuildPending = false;
			TalkManager.note(s.jenId, "Finished building " + job.plan.name + ".");
			if (s.blueprint == null && !job.plan.isRedstone())
				TrainingData.recordVerifiedBuild(s.originalPrompt, job.plan, 0);
			say(owner, "Done! \"" + job.plan.name + "\" is finished. (/aibuild undo to remove it, \"jen, change ...\" to edit)");
			return;
		}
		s.state = State.TESTING;
		say(owner, "Built. Testing the redstone (" + job.plan.tests.size() + " tests)...");
		int gen = s.generation;
		RedstoneTester.run((ServerLevel) jen.level(), job, () -> s.generation == gen, report -> {
			ServerPlayer o = owner(server, s);
			if (s.trace != null)
				s.trace.tests(report.passedCount(), report.results().size(),
						report.results().stream().filter(r -> !r.passed()).map(r -> r.name() + ": " + String.join("; ", r.failures())).toList());
			if (report.allPassed()) {
				s.state = State.IDLE;
				s.rebuildPending = false;
				TalkManager.note(s.jenId, "Built " + job.plan.name + " and all redstone tests passed.");
				if (s.blueprint == null)
					TrainingData.recordVerifiedBuild(s.originalPrompt, job.plan, report.results().size());
				else
					markVerified(s.blueprint);
				say(o, "All " + report.results().size() + " tests passed. \"" + job.plan.name + "\" works!");
				return;
			}
			RedstoneTester.TestResult firstFail = report.results().stream().filter(r -> !r.passed()).findFirst().orElse(null);
			String reason = firstFail == null ? "a test failed" : firstFail.name() + ": " + (firstFail.failures().isEmpty() ? "failed" : firstFail.failures().get(0));
			say(o, report.passedCount() + "/" + report.results().size() + " tests passed. Failed " + LlmClient.truncate(reason, 200));
			if (s.repairsLeft > 0) {
				s.rebuildPending = true;
				s.state = State.THINKING;
				repairOrGiveUp(server, jen, s, report.forModel() + "\nFind the design error, explain the fix in \"design\" and return the COMPLETE corrected plan JSON.", reason, true);
			} else {
				// measurement: keep the failing tests that were left when repair ran out
				AibuilderMod.LOGGER.warn("[AIBuilder] Repair attempts used up with failing redstone tests{}:\n{}", s.trace == null ? "" : " (run " + s.trace.runId + ")", report.forModel());
				if (s.trace != null)
					s.trace.gaveUp(report.forModel());
				s.state = State.IDLE;
				s.rebuildPending = false;
				TalkManager.note(s.jenId, "Built " + job.plan.name + " but redstone tests still fail: " + LlmClient.truncate(reason, 120));
				say(o, "I'm out of repair attempts. I left the build in place so you can inspect it (/aibuild undo removes it).");
			}
		});
	}

	// ------------------------------------------------------------------ player controls

	public static void cancel(ServerPlayer player) {
		JenEntity jen = findOwnedJen(player);
		Session s = jen == null ? null : existingSession(jen);
		if (s == null || s.state == State.IDLE) {
			say(player, "I'm not doing anything right now.");
			return;
		}
		s.generation++;
		if (s.state == State.BUILDING && s.job != null)
			s.undo.push(s.job.originals()); // so a half-built structure can still be undone
		s.state = State.IDLE;
		s.rebuildPending = false;
		say(player, "Stopped.");
	}

	public static void undo(ServerPlayer player) {
		JenEntity jen = findOwnedJen(player);
		Session s = jen == null ? null : existingSession(jen);
		if (s == null || s.undo.isEmpty()) {
			say(player, "There is nothing to undo.");
			return;
		}
		if (s.state != State.IDLE) {
			s.generation++;
			s.state = State.IDLE;
		}
		int n = BuildJob.restore(player.level(), s.undo.pop());
		s.lastPlan = null;
		s.transform = null;
		s.job = null;
		s.rebuildPending = false;
		say(player, "Undone (" + n + " blocks restored).");
	}

	public static void setFollow(ServerPlayer player, boolean follow) {
		JenEntity jen = findOwnedJen(player);
		if (jen == null) {
			say(player, "You don't have a Jen nearby.");
			return;
		}
		session(jen).follow = follow;
		say(player, follow ? "Following you." : "I'll wait here.");
	}

	public static void retest(ServerPlayer player) {
		JenEntity jen = findOwnedJen(player);
		Session s = jen == null ? null : existingSession(jen);
		if (s == null || s.job == null || s.state != State.IDLE || s.job.plan.tests.isEmpty()) {
			say(player, "There is no finished redstone build to test.");
			return;
		}
		s.state = State.TESTING;
		int gen = s.generation;
		RedstoneTester.run(player.level(), s.job, () -> s.generation == gen, report -> {
			s.state = State.IDLE;
			say(player, report.passedCount() + "/" + report.results().size() + " tests passed.");
			for (RedstoneTester.TestResult r : report.results())
				if (!r.passed())
					say(player, "FAIL " + r.name() + ": " + String.join("; ", r.failures()));
		});
	}

	public static String status(ServerPlayer player) {
		JenEntity jen = findOwnedJen(player);
		Session s = jen == null ? null : existingSession(jen);
		AIBuilderConfig cfg = AIBuilderConfig.get();
		String model = "model " + (cfg.model.isBlank() ? "(whatever is loaded)" : cfg.model) + " @ " + cfg.baseUrl + " (" + ModelStatus.describe() + ")";
		if (s == null)
			return "No Jen working for you yet. " + model;
		String job = s.job == null ? "" : ", last build \"" + s.job.plan.name + "\" " + s.job.progressPercent() + "%";
		return "Jen is " + s.state.name().toLowerCase() + (s.follow ? " (following)" : " (staying)") + job + ". " + model;
	}

	/** Name of the last structure Jen built or is building, for talk context. */
	public static @Nullable String lastBuildName(JenEntity jen) {
		Session s = existingSession(jen);
		return s == null || s.job == null ? null : s.job.plan.name;
	}

	/** e.g. "idle", "building small cabin (40%)", "designing a structure" - for talk context. */
	public static String describeActivity(JenEntity jen) {
		Session s = existingSession(jen);
		if (s == null)
			return "idle";
		return switch (s.state) {
			case IDLE -> s.follow ? "idle and following the player" : "idle and staying in place";
			case THINKING -> "designing a structure";
			case BUILDING -> s.job == null ? "building" : "building " + s.job.plan.name + " (" + s.job.progressPercent() + "%)";
			case TESTING -> "testing redstone";
		};
	}

	public static @Nullable JenEntity findOwnedJen(ServerPlayer player) {
		List<JenEntity> nearby = player.level().getEntitiesOfClass(JenEntity.class, new AABB(player.blockPosition()).inflate(160),
				j -> j.isAlive() && ownerOf(j).map(player.getUUID()::equals).orElse(false));
		nearby.sort(Comparator.comparingDouble(j -> j.distanceToSqr(player)));
		return nearby.isEmpty() ? null : nearby.get(0);
	}

	public static void clearAll() {
		SESSIONS.clear();
	}

	// ------------------------------------------------------------------ chat

	static @Nullable ServerPlayer owner(MinecraftServer server, Session s) {
		return s.ownerId == null ? null : server.getPlayerList().getPlayer(s.ownerId);
	}

	public static void say(@Nullable ServerPlayer player, String text) {
		if (player != null)
			player.sendSystemMessage(Component.literal("<Jen> ").withStyle(ChatFormatting.LIGHT_PURPLE).append(Component.literal(text).withStyle(ChatFormatting.WHITE)));
	}
}
