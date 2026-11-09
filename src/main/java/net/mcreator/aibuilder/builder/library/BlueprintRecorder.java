package net.mcreator.aibuilder.builder.library;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.plan.BuildPlan;
import net.mcreator.aibuilder.builder.plan.PlanTransform;
import net.mcreator.aibuilder.builder.plan.PlanValidator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * "Teaching" Jen: captures a working contraption the player built and records how it behaves.
 *
 * 1. The region is copied into the canonical frame (the side the player is looking from becomes the front/south).
 * 2. For every lever and button inside, the recorder flips/presses it in the real world, waits, and diffs the
 *    observable outputs (pistons extended, lamps lit, doors open, dispensers triggered, blocks moved).
 *    Those diffs become the design's tests, so later builds of it - or of plans that reuse it as a module - can be verified.
 */
public final class BlueprintRecorder {
	public static final int MAX_SIZE = 48;
	private static final int WAIT = 10;
	private static final int BUTTON_WAIT = 4;
	private static final int BUTTON_RESET = 40;
	private static final int MAX_EXPECTATIONS = 12;

	private BlueprintRecorder() {
	}

	public static void learn(ServerPlayer player, String name, BlockPos a, BlockPos b, String description, Consumer<String> report) {
		ServerLevel level = player.level();
		BlockPos min = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
		BlockPos max = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
		if (max.getX() - min.getX() >= MAX_SIZE || max.getY() - min.getY() >= MAX_SIZE || max.getZ() - min.getZ() >= MAX_SIZE) {
			report.accept("That region is too big (max " + MAX_SIZE + " per side).");
			return;
		}

		// world -> canonical: undo the rotation that a build facing this way would apply
		Direction facing = player.getDirection();
		PlanTransform toWorldRot = new PlanTransform(PlanTransform.rotationFor(facing), BlockPos.ZERO);
		Map<BlockPos, BlockPos> localOf = new LinkedHashMap<>();
		Map<BlockPos, BlockState> raw = new LinkedHashMap<>();
		int lx = Integer.MAX_VALUE, ly = Integer.MAX_VALUE, lz = Integer.MAX_VALUE;
		List<BlockPos> inputs = new ArrayList<>();
		for (BlockPos p : BlockPos.betweenClosed(min, max)) {
			BlockPos wp = p.immutable();
			BlockState s = level.getBlockState(wp);
			BlockPos rotated = inverseRotate(wp.subtract(min), toWorldRot);
			lx = Math.min(lx, rotated.getX());
			ly = Math.min(ly, rotated.getY());
			lz = Math.min(lz, rotated.getZ());
			localOf.put(wp, rotated);
			raw.put(wp, s);
			if (s.getBlock() instanceof LeverBlock || s.getBlock() instanceof ButtonBlock)
				inputs.add(wp);
		}
		BlockPos shift = new BlockPos(-lx, -ly, -lz);
		localOf.replaceAll((w, l) -> l.offset(shift));
		Map<BlockPos, BlockState> blocks = new LinkedHashMap<>();
		boolean anything = false;
		for (Map.Entry<BlockPos, BlockState> e : raw.entrySet()) {
			blocks.put(localOf.get(e.getKey()), toWorldRot.toLocal(e.getValue()));
			anything |= !e.getValue().isAir();
		}
		if (!anything) {
			report.accept("That region is empty.");
			return;
		}
		// buttons must be unpressed and the contraption at rest before recording
		for (BlockPos in : inputs) {
			BlockState s = level.getBlockState(in);
			if (s.getBlock() instanceof ButtonBlock && s.getValue(BlockStateProperties.POWERED)) {
				report.accept("A button at " + in.toShortString() + " is still pressed. Wait a moment and try again.");
				return;
			}
		}

		String desc = description == null || description.isBlank() ? name.replace('_', ' ') : description;
		if (inputs.isEmpty()) {
			save(player, name, blocks, List.of(), desc, report, "No levers or buttons found, so no behaviour was recorded (saved as a plain design).");
			return;
		}
		report.accept("Recording how it works: " + inputs.size() + " input(s)... don't touch it for a few seconds.");
		recordBehaviour(level, min, max, localOf, inputs, (tests, notes) -> save(player, name, blocks, tests, desc, report, String.join(" ", notes)));
	}

	/**
	 * Records the behaviour of a design Jen just built (e.g. an imported schematic) and stores the tests with that
	 * library entry. {@code job} gives the exact world->design coordinate mapping.
	 */
	public static void recordBuilt(ServerLevel level, BlueprintLibrary.Entry entry, net.mcreator.aibuilder.builder.BuildJob job, Consumer<String> report) {
		Map<BlockPos, BlockPos> localOf = new LinkedHashMap<>();
		List<BlockPos> inputs = new ArrayList<>();
		int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
		for (net.mcreator.aibuilder.builder.BuildJob.Step st : job.steps()) {
			BlockPos w = st.world();
			localOf.put(w, st.local());
			x0 = Math.min(x0, w.getX());
			y0 = Math.min(y0, w.getY());
			z0 = Math.min(z0, w.getZ());
			x1 = Math.max(x1, w.getX());
			y1 = Math.max(y1, w.getY());
			z1 = Math.max(z1, w.getZ());
			Block b = level.getBlockState(w).getBlock();
			if (b instanceof LeverBlock || b instanceof ButtonBlock)
				inputs.add(w);
		}
		if (inputs.isEmpty()) {
			report.accept("\"" + entry.name + "\" has no levers or buttons, so there is nothing to record.");
			return;
		}
		report.accept("Recording \"" + entry.name + "\": " + inputs.size() + " input(s)...");
		recordBehaviour(level, new BlockPos(x0, y0, z0), new BlockPos(x1, y1, z1), localOf, inputs, (tests, notes) -> {
			entry.tests = new ArrayList<>(tests);
			entry.verified = !tests.isEmpty();
			try {
				BlueprintLibrary.saveMeta(entry);
				report.accept("Recorded " + tests.size() + " tests for \"" + entry.name + "\"" + (entry.verified ? " - it is now verified." : ".") + " " + String.join(" ", notes));
			} catch (Exception ex) {
				report.accept("Could not save the tests: " + ex.getMessage());
			}
		});
	}

	private static void recordBehaviour(ServerLevel level, BlockPos min, BlockPos max, Map<BlockPos, BlockPos> localOf, List<BlockPos> inputs,
			java.util.function.BiConsumer<List<BuildPlan.Test>, List<String>> done) {
		List<BuildPlan.Test> tests = new ArrayList<>();
		List<String> notes = new ArrayList<>();
		recordInput(level, inputs, 0, min, max, localOf, tests, notes, () -> done.accept(tests, notes));
	}

	/** Records input #i, then continues with the next one. */
	private static void recordInput(ServerLevel level, List<BlockPos> inputs, int i, BlockPos min, BlockPos max, Map<BlockPos, BlockPos> localOf, List<BuildPlan.Test> tests,
			List<String> notes, Runnable done) {
		if (i >= inputs.size()) {
			done.run();
			return;
		}
		BlockPos in = inputs.get(i);
		BlockPos local = localOf.get(in);
		BlockState s = level.getBlockState(in);
		Map<BlockPos, String> before = observe(level, min, max, in);
		Runnable next = () -> AibuilderMod.queueServerWork(WAIT, () -> recordInput(level, inputs, i + 1, min, max, localOf, tests, notes, done));
		String where = PlanValidator.str(local);

		if (s.getBlock() instanceof LeverBlock lever) {
			lever.pull(s, level, in, null);
			AibuilderMod.queueServerWork(WAIT, () -> {
				Map<BlockPos, String> on = observe(level, min, max, in);
				List<BuildPlan.Expectation> exOn = diff(before, on, localOf);
				BlockState now = level.getBlockState(in);
				if (now.getBlock() instanceof LeverBlock l2)
					l2.pull(now, level, in, null);
				AibuilderMod.queueServerWork(WAIT, () -> {
					Map<BlockPos, String> off = observe(level, min, max, in);
					List<BuildPlan.Expectation> exOff = diff(on, off, localOf);
					if (exOn.isEmpty())
						notes.add("The lever at " + where + " didn't change anything visible.");
					else {
						tests.add(new BuildPlan.Test("lever " + where + " on", "toggle_lever", local, WAIT, exOn));
						tests.add(new BuildPlan.Test("lever " + where + " off", "toggle_lever", local, WAIT, exOff));
					}
					next.run();
				});
			});
		} else if (s.getBlock() instanceof ButtonBlock button) {
			button.press(s, level, in, null);
			AibuilderMod.queueServerWork(BUTTON_WAIT, () -> {
				Map<BlockPos, String> pressed = observe(level, min, max, in);
				List<BuildPlan.Expectation> exPress = diff(before, pressed, localOf);
				AibuilderMod.queueServerWork(BUTTON_RESET, () -> {
					Map<BlockPos, String> after = observe(level, min, max, in);
					List<BuildPlan.Expectation> exAfter = diff(before, after, localOf);
					if (exPress.isEmpty() && exAfter.isEmpty())
						notes.add("The button at " + where + " didn't change anything visible.");
					else {
						tests.add(new BuildPlan.Test("press button " + where, "press_button", local, BUTTON_WAIT, exPress));
						// state after the pulse (stateful circuits like T flip-flops keep their new state)
						List<BuildPlan.Expectation> settle = new ArrayList<>(exAfter);
						for (BuildPlan.Expectation e : exPress)
							if (settle.stream().noneMatch(x -> x.pos().equals(e.pos())))
								settle.add(expectation(e.pos(), before.get(worldOf(localOf, e.pos()))));
						tests.add(new BuildPlan.Test("after button " + where + " pulse", "none", null, BUTTON_RESET - BUTTON_WAIT, settle));
						if (!exAfter.isEmpty())
							notes.add("The button at " + where + " leaves the circuit in a new state (stateful design).");
					}
					next.run();
				});
			});
		} else {
			next.run();
		}
	}

	/** Observable outputs in the region, as "pos -> signature". */
	private static Map<BlockPos, String> observe(ServerLevel level, BlockPos min, BlockPos max, BlockPos input) {
		Map<BlockPos, String> out = new LinkedHashMap<>();
		for (BlockPos p : BlockPos.betweenClosed(min, max)) {
			if (p.equals(input))
				continue;
			BlockState s = level.getBlockState(p);
			Block b = s.getBlock();
			StringBuilder sig = new StringBuilder("block=").append(BuiltInRegistries.BLOCK.getKey(b));
			if (b instanceof PistonBaseBlock)
				prop(sig, s, BlockStateProperties.EXTENDED);
			if (b instanceof RedstoneLampBlock)
				prop(sig, s, BlockStateProperties.LIT);
			if (b instanceof DoorBlock || b instanceof TrapDoorBlock || b instanceof FenceGateBlock)
				prop(sig, s, BlockStateProperties.OPEN);
			if (b instanceof DispenserBlock)
				prop(sig, s, BlockStateProperties.TRIGGERED);
			out.put(p.immutable(), sig.toString());
		}
		return out;
	}

	private static void prop(StringBuilder sig, BlockState s, BooleanProperty p) {
		if (s.hasProperty(p))
			sig.append(';').append(p.getName()).append('=').append(s.getValue(p));
	}

	private static List<BuildPlan.Expectation> diff(Map<BlockPos, String> a, Map<BlockPos, String> b, Map<BlockPos, BlockPos> localOf) {
		List<BuildPlan.Expectation> out = new ArrayList<>();
		for (Map.Entry<BlockPos, String> e : b.entrySet()) {
			String old = a.get(e.getKey());
			if (old == null || old.equals(e.getValue()))
				continue;
			BlockPos local = localOf.get(e.getKey());
			if (local == null)
				continue;
			out.add(expectation(local, e.getValue()));
			if (out.size() >= MAX_EXPECTATIONS)
				break;
		}
		return out;
	}

	/** Turns a signature into an expectation: a boolean property if it has one, otherwise the block id. */
	private static BuildPlan.Expectation expectation(BlockPos local, String sig) {
		String block = null;
		for (String part : sig.split(";")) {
			String[] kv = part.split("=", 2);
			if (kv[0].equals("block"))
				block = kv[1];
			else
				return new BuildPlan.Expectation(local, kv[0], kv[1], null, null);
		}
		return new BuildPlan.Expectation(local, null, null, block, null);
	}

	private static BlockPos worldOf(Map<BlockPos, BlockPos> localOf, BlockPos local) {
		for (Map.Entry<BlockPos, BlockPos> e : localOf.entrySet())
			if (e.getValue().equals(local))
				return e.getKey();
		return BlockPos.ZERO;
	}

	private static BlockPos inverseRotate(BlockPos p, PlanTransform t) {
		return switch (t.rotation()) {
			case CLOCKWISE_90 -> p.rotate(Rotation.COUNTERCLOCKWISE_90);
			case COUNTERCLOCKWISE_90 -> p.rotate(Rotation.CLOCKWISE_90);
			default -> p.rotate(t.rotation());
		};
	}

	private static void save(ServerPlayer player, String name, Map<BlockPos, BlockState> blocks, List<BuildPlan.Test> tests, String desc, Consumer<String> report, String notes) {
		try {
			BlueprintLibrary.Entry e = BlueprintLibrary.saveCaptured(name, blocks, tests, desc, player.getName().getString());
			report.accept("Learned \"" + e.name + "\" (" + blocks.values().stream().filter(s -> !s.isAir()).count() + " blocks, " + tests.size() + " recorded tests"
					+ (e.verified ? ", verified" : "") + "). " + notes);
		} catch (Exception ex) {
			AibuilderMod.LOGGER.error("[AIBuilder] Could not save blueprint {}", name, ex);
			report.accept("Could not save it: " + ex.getMessage());
		}
	}
}
