package net.mcreator.aibuilder.builder;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.plan.BuildPlan;
import net.mcreator.aibuilder.builder.plan.PlanValidator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

/**
 * Runs the model's redstone tests in the real world: flips levers, presses buttons, places redstone blocks,
 * waits real game ticks, then reads block states. The report is written in the plan's canonical frame
 * so it can be sent straight back to the model for a repair.
 */
public final class RedstoneTester {
	public record TestResult(String name, boolean passed, List<String> failures) {
	}

	public record Report(List<TestResult> results, String restingState, String finalState) {
		public boolean allPassed() {
			return results.stream().allMatch(TestResult::passed);
		}

		public long passedCount() {
			return results.stream().filter(TestResult::passed).count();
		}

		public String forModel() {
			StringBuilder sb = new StringBuilder("I built your plan in the world and ran your tests.\nResults:\n");
			for (TestResult r : results) {
				sb.append(r.passed ? "- PASS " : "- FAIL ").append(r.name).append('\n');
				for (String f : r.failures)
					sb.append("    ").append(f).append('\n');
			}
			sb.append("\nResting state right after building, before any test (canonical coordinates, only redstone-related blocks):\n").append(restingState);
			sb.append("\nState after all tests:\n").append(finalState);
			return sb.toString();
		}
	}

	private static final int SETTLE_TICKS = 10;

	private RedstoneTester() {
	}

	/**
	 * Must be called on the server thread. {@code stillValid} lets the session abort if the player cancels.
	 */
	public static void run(ServerLevel level, BuildJob job, BooleanSupplier stillValid, Consumer<Report> done) {
		List<BuildPlan.Test> tests = job.plan.tests;
		List<TestResult> results = new ArrayList<>();
		Map<BlockPos, BlockState> powerBlocks = new HashMap<>();
		String[] resting = new String[1];

		Runnable[] runTest = new Runnable[1];
		int[] index = {0};
		runTest[0] = () -> {
			if (!stillValid.getAsBoolean())
				return;
			if (index[0] >= tests.size()) {
				String fin = snapshot(level, job);
				powerBlocks.forEach((p, original) -> level.setBlock(p, original, Block.UPDATE_ALL));
				done.accept(new Report(results, resting[0], fin));
				return;
			}
			BuildPlan.Test t = tests.get(index[0]++);
			String actionError = null;
			try {
				actionError = doAction(level, job, t, powerBlocks);
			} catch (Exception e) {
				actionError = "the action crashed: " + e;
				AibuilderMod.LOGGER.warn("[AIBuilder] test action failed", e);
			}
			if (actionError != null) {
				results.add(new TestResult(t.name(), false, List.of(actionError)));
				AibuilderMod.queueServerWork(1, runTest[0]);
				return;
			}
			AibuilderMod.queueServerWork(t.waitTicks(), () -> {
				if (!stillValid.getAsBoolean())
					return;
				List<String> failures = new ArrayList<>();
				for (BuildPlan.Expectation e : t.expect()) {
					String f = check(level, job, e);
					if (f != null)
						failures.add(f);
				}
				results.add(new TestResult(t.name(), failures.isEmpty(), failures));
				AibuilderMod.queueServerWork(2, runTest[0]);
			});
		};

		AibuilderMod.queueServerWork(SETTLE_TICKS, () -> {
			resting[0] = snapshot(level, job);
			runTest[0].run();
		});
	}

	private static String doAction(ServerLevel level, BuildJob job, BuildPlan.Test t, Map<BlockPos, BlockState> powerBlocks) {
		if (t.actionPos() == null || t.actionType().equals("none"))
			return null;
		BlockPos wp = job.transform.toWorld(t.actionPos());
		BlockState s = level.getBlockState(wp);
		String where = PlanValidator.str(t.actionPos());
		switch (t.actionType()) {
			case "toggle_lever" -> {
				if (!(s.getBlock() instanceof LeverBlock lever))
					return "action failed: no lever at " + where + " (found " + local(job, s) + ")";
				lever.pull(s, level, wp, null);
			}
			case "press_button" -> {
				if (!(s.getBlock() instanceof ButtonBlock button))
					return "action failed: no button at " + where + " (found " + local(job, s) + ")";
				button.press(s, level, wp, null);
			}
			case "power" -> {
				if (!s.isAir() && !s.canBeReplaced())
					return "action failed: \"power\" needs an empty position but " + where + " contains " + local(job, s);
				powerBlocks.putIfAbsent(wp, s);
				job.remember(wp, s);
				level.setBlock(wp, Blocks.REDSTONE_BLOCK.defaultBlockState(), Block.UPDATE_ALL);
			}
			case "unpower" -> {
				BlockState original = powerBlocks.remove(wp);
				if (original == null)
					return "action failed: no redstone block was placed at " + where + " by a \"power\" action";
				level.setBlock(wp, original, Block.UPDATE_ALL);
			}
			default -> {
			}
		}
		return null;
	}

	private static String check(ServerLevel level, BuildJob job, BuildPlan.Expectation e) {
		BlockPos wp = job.transform.toWorld(e.pos());
		BlockState actual = level.getBlockState(wp);
		if (e.property() != null) {
			for (Property<?> p : actual.getProperties()) {
				if (p.getName().equals(e.property())) {
					String v = valueName(actual, p);
					return v.equalsIgnoreCase(e.equals()) ? null : "expected " + e.describe() + " but it is " + v + " (block: " + local(job, actual) + ")";
				}
			}
			return "expected " + e.describe() + " but " + local(job, actual) + " has no property '" + e.property() + "'";
		}
		if (e.block() != null) {
			String want = e.block().contains("[") ? e.block().substring(0, e.block().indexOf('[')) : e.block();
			if (!want.contains(":"))
				want = "minecraft:" + want;
			String got = BuiltInRegistries.BLOCK.getKey(actual.getBlock()).toString();
			return got.equals(want) ? null : "expected " + e.describe() + " but found " + local(job, actual);
		}
		boolean powered = isPowered(level, wp, actual);
		return powered == Boolean.TRUE.equals(e.powered()) ? null
				: "expected " + e.describe() + " but it is " + (powered ? "powered" : "NOT powered") + " (block: " + local(job, actual) + ", best neighbour signal " + level.getBestNeighborSignal(wp) + ")";
	}

	static boolean isPowered(ServerLevel level, BlockPos wp, BlockState s) {
		if (s.hasProperty(BlockStateProperties.POWERED) && s.getValue(BlockStateProperties.POWERED))
			return true;
		if (s.hasProperty(BlockStateProperties.POWER) && s.getValue(BlockStateProperties.POWER) > 0)
			return true;
		if (s.hasProperty(BlockStateProperties.LIT) && s.getValue(BlockStateProperties.LIT) && !(s.getBlock() instanceof net.minecraft.world.level.block.RedstoneTorchBlock))
			return true;
		return level.getBestNeighborSignal(wp) > 0;
	}

	/** Lists the redstone-related blocks of the build as they are now, in canonical coordinates and orientation. */
	static String snapshot(ServerLevel level, BuildJob job) {
		StringBuilder sb = new StringBuilder();
		int lines = 0;
		for (BuildJob.Step s : job.steps()) {
			BlockState now = level.getBlockState(s.world());
			boolean relevant = PlanValidator.isRedstoneComponent(s.state()) || PlanValidator.isRedstoneComponent(now) || !now.getBlock().equals(s.state().getBlock());
			if (!relevant)
				continue;
			if (lines++ >= 160) {
				sb.append("... (truncated)\n");
				break;
			}
			sb.append(PlanValidator.str(s.local())).append(' ').append(local(job, now));
			if (!now.getBlock().equals(s.state().getBlock()))
				sb.append("   <-- plan had ").append(local(job, s.state()));
			sb.append('\n');
		}
		return lines == 0 ? "(no redstone blocks)\n" : sb.toString();
	}

	private static String local(BuildJob job, BlockState worldState) {
		return BlockStateParser.serialize(job.transform.toLocal(worldState));
	}

	private static <T extends Comparable<T>> String valueName(BlockState s, Property<T> p) {
		return p.getName(s.getValue(p));
	}
}
