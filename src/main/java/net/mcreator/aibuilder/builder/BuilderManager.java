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
import net.mcreator.aibuilder.builder.llm.ModelStatus;
import net.mcreator.aibuilder.builder.plan.BuildPlan;
import net.mcreator.aibuilder.builder.plan.PlanParser;
import net.mcreator.aibuilder.builder.plan.PlanTransform;
import net.mcreator.aibuilder.builder.plan.PlanValidator;
import net.mcreator.aibuilder.builder.talk.TalkManager;
import net.mcreator.aibuilder.builder.bench.RunTrace;
import net.mcreator.aibuilder.builder.library.BlueprintLibrary;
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
 * Builds: a computed plan (voxel generator, redstone compiler, library design) -> parse/validate -> Jen builds -> redstone
 * tests. The model never writes blocks: {@code talk/BuildRouter} picks the route from the planner's spec. One {@link Session}
 * per Jen. Everything here runs on the server thread except generation.
 */
public final class BuilderManager {
	public enum State {
		/** PLANNING: a model call for a build is running (planner, layout or spec edit); nothing is placed yet. */
		IDLE, PLANNING, THINKING, BUILDING, TESTING
	}

	/** A structure Jen built in this session, with its world bounding box so follow-up parts can be placed relative to it. */
	public record PlacedBuild(String name, String kind, BlockPos min, BlockPos max, net.minecraft.core.Direction facing, PlanTransform transform) {
		public int sizeX() {
			return max.getX() - min.getX() + 1;
		}

		public int sizeY() {
			return max.getY() - min.getY() + 1;
		}

		public int sizeZ() {
			return max.getZ() - min.getZ() + 1;
		}

		/** Plain-English location relative to the player, e.g. "12x4x12, 8 blocks north of the player". */
		public String describeFrom(BlockPos playerFeet) {
			int cx = Math.floorDiv(min.getX() + max.getX(), 2), cz = Math.floorDiv(min.getZ() + max.getZ(), 2);
			int dx = cx - playerFeet.getX(), dz = cz - playerFeet.getZ();
			int dist = (int) Math.round(Math.hypot(dx, dz));
			String size = sizeX() + "x" + sizeY() + "x" + sizeZ();
			if (dist <= 2)
				return size + ", right next to the player";
			String dir = Math.abs(dx) > Math.abs(dz) * 2 ? (dx > 0 ? "east" : "west")
					: Math.abs(dz) > Math.abs(dx) * 2 ? (dz > 0 ? "south" : "north")
					: (dz > 0 ? "south-" : "north-") + (dx > 0 ? "east" : "west");
			return size + ", " + dist + " blocks " + dir + " of the player";
		}
	}

	/** Placement of a new build relative to an existing {@link PlacedBuild} (instead of in front of where the player stands). */
	public record Placement(PlacedBuild target, String relation, int gap) {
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
		/** Where the last build came from (route, spec, generator seed and text), for spec edits. Null before the first build. */
		@Nullable Built built;
		/** The current job is a library blueprint (no model involved). */
		@Nullable String blueprint;
		BlockPos anchorFeet = BlockPos.ZERO;
		net.minecraft.core.Direction anchorFacing = net.minecraft.core.Direction.NORTH;
		/** Player position captured when the request was spoken, so walking during PLANNING doesn't shift a "here" build. */
		@Nullable BlockPos pendingAnchorFeet;
		net.minecraft.core.@Nullable Direction pendingAnchorFacing;
		/** Relative placement for the next NEW build (when adding a part next to / on an existing build). */
		@Nullable Placement pendingPlacement;
		final Deque<LinkedHashMap<BlockPos, BlockState>> undo = new ArrayDeque<>();
		/** Placed builds in lockstep with {@link #undo}, newest first. */
		final Deque<PlacedBuild> builds = new ArrayDeque<>();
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

		public @Nullable RunTrace trace() {
			return trace;
		}

		public @Nullable Built built() {
			return built;
		}

		public @Nullable PlacedBuild lastBuild() {
			return builds.peek();
		}

		/** Most recent placed build whose kind or name matches {@code hint}, else the most recent build. */
		public @Nullable PlacedBuild findBuild(@Nullable String hint) {
			if (hint != null && !hint.isBlank()) {
				String h = hint.toLowerCase(java.util.Locale.ROOT);
				for (PlacedBuild b : builds)
					if (b.kind().equalsIgnoreCase(h) || b.name().toLowerCase(java.util.Locale.ROOT).contains(h))
						return b;
			}
			return builds.peek();
		}

		List<BlockPos[]> occupiedBoxes() {
			List<BlockPos[]> out = new ArrayList<>(builds.size());
			for (PlacedBuild b : builds)
				out.add(new BlockPos[]{b.min(), b.max()});
			return out;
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

	/**
	 * A build request in words (/aibuild &lt;text&gt;, "jen, build ..."): one planner call ({@link TalkManager#talk} with build intent)
	 * returns a spec, and {@code talk/BuildRouter} builds it. While the model is offline, ordinary buildings still come from the
	 * voxel generator (from the text alone) and everything else gets the library offer.
	 */
	public static void requestBuild(ServerPlayer player, String prompt) {
		if (ModelStatus.fallbackActive()) {
			offlineBuild(player, prompt);
			return;
		}
		TalkManager.talk(player, prompt, true);
	}

	/** A change to the last build (/aibuild edit, "jen, change ..."): a spec edit, see {@code BuildRouter.edit}. */
	public static void requestEdit(ServerPlayer player, String instruction) {
		net.mcreator.aibuilder.builder.talk.BuildRouter.edit(player, instruction);
	}

	private static void offlineBuild(ServerPlayer player, String prompt) {
		if (net.mcreator.aibuilder.builder.gen.VoxelGenerator.available() && net.mcreator.aibuilder.builder.gen.GeneratedBuild.suitsText(prompt)) {
			long seed = net.mcreator.aibuilder.builder.gen.GeneratedBuild.newSeed();
			buildComputed(player, prompt, net.mcreator.aibuilder.builder.gen.GeneratedBuild.fromText(prompt, seed),
					"My model is offline, so I'll imagine \"" + LlmClient.truncate(prompt, 60) + "\" from your words alone...", new Built("generator", null, seed, prompt), Mode.NEW);
			return;
		}
		sayOffline(player, prompt);
	}

	/** Model offline: say so, and offer what can be built without it (library designs, best matches first). */
	static void sayOffline(ServerPlayer player, String prompt) {
		List<BlueprintLibrary.Entry> matches = BlueprintLibrary.search(prompt, 5);
		List<BlueprintLibrary.Entry> offer = matches.isEmpty() ? BlueprintLibrary.all().stream().limit(8).toList() : matches;
		String designs = offer.stream().map(e -> e.name).collect(java.util.stream.Collectors.joining(", "));
		say(player, "I can't plan \"" + LlmClient.truncate(prompt, 60) + "\" without my model, and it's offline right now. "
				+ (designs.isEmpty() ? "My library is empty, so I can't build anything new until it's back."
						: "From my library I can build " + (matches.isEmpty() ? "" : "(closest first) ") + designs + ". Use /aibuild library build <name>."));
	}

	/** What a computed build came from, kept in the session so it can be edited: route, spec, generator seed and text. */
	public record Built(String route, com.google.gson.@Nullable JsonObject spec, long seed, String genText) {
	}

	/**
	 * NEW: a new build in front of the player. REPLACE: remove the last build, then build at the same place (structural edit).
	 * OVERLAY: build over the last one, only changed blocks are placed (palette edit). DIFF: like OVERLAY, and blocks of the last
	 * build that the new plan no longer has are removed (part edits of a composed build: unchanged parts are not touched).
	 */
	public enum Mode {
		NEW, REPLACE, OVERLAY, DIFF
	}

	/** /aibuild generate (no planner call): plan JSON from the voxel generator. */
	public static void buildGenerated(ServerPlayer player, String description, String planJson) {
		buildComputed(player, description, planJson, "Imagining \"" + LlmClient.truncate(description, 80) + "\"...", null, Mode.NEW);
	}

	/**
	 * Builds plan JSON that was computed without a plan-writing model (voxel generator, redstone compiler). Generate ops run off
	 * the server thread first; then the plan is parsed, validated and built. Tests in the plan run as usual; problems are reported
	 * (there is no repair loop).
	 */
	public static void buildComputed(ServerPlayer player, String description, String planJson, String saying, @Nullable Built built, Mode mode) {
		buildComputed(player, description, planJson, saying, built, mode, null);
	}

	/**
	 * Builds plan JSON that was computed without a plan-writing model (voxel generator, redstone compiler). When {@code mode} is
	 * {@link Mode#NEW} and {@code placement} is non-null, places the build relative to that existing build instead of in front of
	 * where the player is standing.
	 */
	public static void buildComputed(ServerPlayer player, String description, String planJson, String saying, @Nullable Built built, Mode mode,
			@Nullable Placement placement) {
		JenEntity jen = findOrSummonJen(player, () -> buildComputed(player, description, planJson, saying, built, mode, placement));
		if (jen == null)
			return;
		Session s = session(jen);
		if (s.state != State.IDLE) {
			say(player, "I'm busy (" + s.state.name().toLowerCase() + "). Say \"jen stop\" or use /aibuild cancel first.");
			return;
		}
		if (mode != Mode.NEW && (s.transform == null || s.lastPlan == null)) {
			say(player, "There is nothing to change yet. Ask me to build something first.");
			return;
		}
		s.generation++;
		int gen = s.generation;
		s.originalPrompt = description;
		if (mode == Mode.NEW) {
			s.transform = null;
			s.pendingPlacement = placement;
			if (placement != null) {
				s.anchorFeet = placement.target().min();
				s.anchorFacing = placement.target().facing();
			} else if (s.pendingAnchorFeet != null && s.pendingAnchorFacing != null) {
				s.anchorFeet = s.pendingAnchorFeet;
				s.anchorFacing = s.pendingAnchorFacing;
			} else {
				s.anchorFeet = player.blockPosition();
				s.anchorFacing = player.getDirection();
			}
		} else {
			s.pendingPlacement = null;
		}
		s.pendingAnchorFeet = null;
		s.pendingAnchorFacing = null;
		s.blueprint = null;
		s.built = built;
		s.state = State.THINKING;
		say(player, saying);
		MinecraftServer server = player.level().getServer();
		RunTrace trace = s.trace;
		long t0 = System.nanoTime();
		java.util.concurrent.CompletableFuture.runAsync(() -> net.mcreator.aibuilder.builder.gen.VoxelGenerator.warm(planJson))
				.whenComplete((v, err) -> server.execute(() -> {
					if (s.generation != gen)
						return;
					if (trace != null)
						trace.generated((System.nanoTime() - t0) / 1_000_000);
					acceptPlan(server, jen, s, planJson, mode);
				}));
	}

	/** Parses and validates a computed plan and starts the build (or reports the problems). */
	private static void acceptPlan(MinecraftServer server, JenEntity jen, Session s, String planJson, Mode mode) {
		ServerPlayer owner = owner(server, s);
		BuildPlan plan;
		List<String> warnings;
		try {
			plan = PlanParser.parse(planJson);
			PlanValidator.Result v = PlanValidator.validate(plan);
			if (!v.ok())
				throw new PlanParser.PlanException(v.errors());
			warnings = v.warnings();
		} catch (PlanParser.PlanException e) {
			if (s.trace != null)
				s.trace.planInvalid(e.problems);
			AibuilderMod.LOGGER.warn("[AIBuilder] Computed plan for \"{}\" has problems:\n- {}", s.originalPrompt, String.join("\n- ", e.problems));
			s.state = State.IDLE;
			TalkManager.note(s.jenId, "Could not build " + s.originalPrompt + ": " + LlmClient.truncate(e.problems.get(0), 120));
			say(owner, "Sorry, that didn't work out: " + LlmClient.truncate(e.problems.get(0), 240)
					+ (e.problems.size() > 1 ? " (and " + (e.problems.size() - 1) + " more problem(s), see the log)" : ""));
			return;
		}
		if (s.trace != null)
			s.trace.planValid(plan.json);
		ServerLevel level = (ServerLevel) jen.level();
		if (s.transform == null) {
			if (s.pendingPlacement != null) {
				Placement pl = s.pendingPlacement;
				s.pendingPlacement = null;
				s.transform = PlanTransform.relativeTo(plan, pl.target().min(), pl.target().max(), pl.target().facing(), pl.relation(), pl.gap(),
						s.occupiedBoxes());
			} else {
				s.transform = PlanTransform.inFrontOf(plan, s.anchorFeet, s.anchorFacing, AIBuilderConfig.get().buildDistance);
			}
		}
		if (mode == Mode.REPLACE && !s.undo.isEmpty()) {
			BuildJob.restore(level, s.undo.pop()); // the old version goes first, so its blocks don't stay behind
			if (!s.builds.isEmpty())
				s.builds.pop();
		}
		if (mode == Mode.DIFF && s.lastPlan != null)
			for (net.minecraft.core.BlockPos p : s.lastPlan.blocks.keySet())
				if (!plan.blocks.containsKey(p) && !s.lastPlan.blocks.get(p).isAir())
					plan.blocks.put(p, net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
		s.lastPlan = plan;
		// an overlay keeps the old blocks: the job then only places what changed (BuildJob skips positions that already match)
		s.job = new BuildJob(plan, s.transform, mode != Mode.OVERLAY && mode != Mode.DIFF && AIBuilderConfig.get().clearBoundingBox);
		s.state = State.BUILDING;
		s.follow = true;
		if (s.trace != null)
			s.trace.buildStarted();
		say(owner, (mode == Mode.OVERLAY ? "Repainting" : mode == Mode.REPLACE || mode == Mode.DIFF ? "Rebuilding" : "Building") + " \"" + plan.name + "\" (" + plan.sizeX() + "x"
				+ plan.sizeY() + "x" + plan.sizeZ() + ", " + plan.blocks.size() + " blocks" + (plan.tests.isEmpty() ? "" : ", " + plan.tests.size() + " redstone tests") + ").");
		for (String w : warnings)
			say(owner, "Note: " + w);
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
		s.blueprint = entry.name;
		s.built = new Built("library", null, 0, entry.name);
		s.originalPrompt = entry.description;
		s.anchorFeet = player.blockPosition();
		s.anchorFacing = player.getDirection();
		// no rotation given: use the design's own default (its .meta.json "rotate"), so its front faces the player
		net.minecraft.world.level.block.Rotation extra = net.mcreator.aibuilder.builder.plan.PlanTransform.parseRotation(rotate != null ? rotate : entry.rotate);
		s.transform = PlanTransform.inFrontOf(plan, s.anchorFeet, s.anchorFacing, AIBuilderConfig.get().buildDistance, extra);
		s.lastPlan = plan;
		s.job = new BuildJob(plan, s.transform, AIBuilderConfig.get().clearBoundingBox);
		s.state = State.BUILDING;
		s.follow = true;
		if (s.trace != null) {
			s.trace.planValid(plan.json);
			s.trace.buildStarted();
		}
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
		recordPlacedBuild(s, job);
		ServerPlayer owner = owner(server, s);
		if (job.plan.tests.isEmpty() || !AIBuilderConfig.get().runRedstoneTests) {
			s.state = State.IDLE;
			TalkManager.note(s.jenId, "Finished building " + job.plan.name + ".");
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
			s.state = State.IDLE;
			if (report.allPassed()) {
				TalkManager.note(s.jenId, "Built " + job.plan.name + " and all redstone tests passed.");
				if (s.blueprint != null)
					markVerified(s.blueprint);
				say(o, "All " + report.results().size() + " tests passed. \"" + job.plan.name + "\" works!");
				return;
			}
			RedstoneTester.TestResult firstFail = report.results().stream().filter(r -> !r.passed()).findFirst().orElse(null);
			String reason = firstFail == null ? "a test failed" : firstFail.name() + ": " + (firstFail.failures().isEmpty() ? "failed" : firstFail.failures().get(0));
			// computed circuits have no repair loop: a failing test points at a compiler or block-behaviour bug, so keep the details
			AibuilderMod.LOGGER.warn("[AIBuilder] Redstone tests failed for {}:\n{}\nPlan: {}", job.plan.name, report.forModel(), job.plan.design);
			TalkManager.note(s.jenId, "Built " + job.plan.name + " but redstone tests fail: " + LlmClient.truncate(reason, 120));
			say(o, report.passedCount() + "/" + report.results().size() + " tests passed. Failed " + LlmClient.truncate(reason, 200)
					+ ". I left the build in place so you can inspect it (/aibuild undo removes it).");
		});
	}

	// ------------------------------------------------------------------ planning (model calls of a build)

	/** True when Jen is currently planning, generating, building or testing. */
	public static boolean isBusy(JenEntity jen) {
		return session(jen).state != State.IDLE;
	}

	/** Remembers where the player was standing when they asked Jen to build, before the planner LLM call runs. */
	public static void captureAnchor(JenEntity jen, ServerPlayer player) {
		Session s = session(jen);
		s.pendingAnchorFeet = player.blockPosition();
		s.pendingAnchorFacing = player.getDirection();
	}

	private static void recordPlacedBuild(Session s, BuildJob job) {
		String kind = s.built != null && s.built.spec() != null && s.built.spec().has("kind") && s.built.spec().get("kind").isJsonPrimitive()
				? s.built.spec().get("kind").getAsString() : "";
		BlockPos[] bounds = PlanTransform.worldBounds(job.plan, job.transform);
		s.builds.push(new PlacedBuild(job.plan.name, kind, bounds[0], bounds[1], s.anchorFacing, job.transform));
		while (s.builds.size() > 10)
			s.builds.removeLast();
	}

	/**
	 * A build's model call starts: Jen is busy (PLANNING) from now on, so undo, cancel, the benchmark harness and a second
	 * request all see it (fix of 7 Dec 2026: she used to stay IDLE for the 2-4 s of the call). Returns the token to hand to
	 * {@link #endPlanning}, or -1 when Jen is busy with something else (nothing changed then).
	 */
	public static int startPlanning(JenEntity jen) {
		Session s = session(jen);
		if (s.state != State.IDLE)
			return -1;
		s.generation++;
		s.state = State.PLANNING;
		return s.generation;
	}

	/**
	 * The model call of {@code token} answered (or failed): back to IDLE. False when the request was cancelled or replaced in
	 * the meantime; then the answer must be dropped.
	 */
	public static boolean endPlanning(JenEntity jen, int token) {
		Session s = existingSession(jen);
		if (s == null || s.generation != token || s.state != State.PLANNING)
			return false;
		s.state = State.IDLE;
		return true;
	}

	/** Undo or cancel while a build is still being planned: forget the request, keep the last build. */
	private static boolean dropPlanning(ServerPlayer player, Session s) {
		if (s.state != State.PLANNING)
			return false;
		s.generation++;
		s.state = State.IDLE;
		s.pendingAnchorFeet = null;
		s.pendingAnchorFacing = null;
		s.pendingPlacement = null;
		TalkManager.releaseFlight(s.jenId);
		say(player, "Okay, never mind.");
		return true;
	}

	// ------------------------------------------------------------------ player controls

	public static void cancel(ServerPlayer player) {
		JenEntity jen = findOwnedJen(player);
		Session s = jen == null ? null : existingSession(jen);
		if (s == null || s.state == State.IDLE) {
			say(player, "I'm not doing anything right now.");
			return;
		}
		if (dropPlanning(player, s))
			return;
		s.generation++;
		if (s.state == State.BUILDING && s.job != null) {
			s.undo.push(s.job.originals()); // so a half-built structure can still be undone
			recordPlacedBuild(s, s.job);
		}
		s.pendingAnchorFeet = null;
		s.pendingAnchorFacing = null;
		s.pendingPlacement = null;
		s.state = State.IDLE;
		say(player, "Stopped.");
	}

	public static void undo(ServerPlayer player) {
		JenEntity jen = findOwnedJen(player);
		Session s = jen == null ? null : existingSession(jen);
		if (s != null && dropPlanning(player, s))
			return; // the build being planned is dropped; the previous build stays
		if (s == null || s.undo.isEmpty()) {
			say(player, "There is nothing to undo.");
			return;
		}
		if (s.state != State.IDLE) {
			s.generation++;
			s.state = State.IDLE;
		}
		int n = BuildJob.restore(player.level(), s.undo.pop());
		if (!s.builds.isEmpty())
			s.builds.pop();
		s.lastPlan = null;
		s.built = null;
		s.transform = null;
		s.job = null;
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
		if (s == null)
			return null;
		PlacedBuild b = s.lastBuild();
		if (b != null)
			return b.name();
		return s.job == null ? null : s.job.plan.name;
	}

	/** Last build with size and direction/distance from the player, for [Game state]. */
	public static @Nullable String describeLastBuild(JenEntity jen, BlockPos playerFeet) {
		Session s = existingSession(jen);
		if (s == null)
			return null;
		PlacedBuild b = s.lastBuild();
		if (b != null)
			return b.name() + " (" + b.describeFrom(playerFeet) + ")";
		return s.job == null ? null : s.job.plan.name;
	}

	/** e.g. "idle", "building small cabin (40%)", "designing a structure" - for talk context. */
	public static String describeActivity(JenEntity jen) {
		Session s = existingSession(jen);
		if (s == null)
			return "idle";
		return switch (s.state) {
			case IDLE -> s.follow ? "idle and following the player" : "idle and staying in place";
			case PLANNING -> "planning a build";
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
