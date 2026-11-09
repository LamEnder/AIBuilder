package net.mcreator.aibuilder.builder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import net.mcreator.aibuilder.builder.plan.BuildPlan;
import net.mcreator.aibuilder.builder.plan.PlanTransform;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An ordered list of block placements in world space, plus the original blocks for undo.
 *
 * Placement order matters a lot for redstone. Like a careful human builder we go:
 * 0 clear air (top-down) -> 1 full blocks (bottom-up) -> 2 partial/attached blocks -> 3 redstone wiring and sources
 * -> 4 active components (pistons, observers, dispensers...) -> 5 fluids.
 * so supports exist before the things that hang on them, and pistons/observers only appear once the circuit around them is complete.
 */
public final class BuildJob {
	public record Step(BlockPos world, BlockPos local, BlockState state) {
	}

	public final BuildPlan plan;
	public final PlanTransform transform;
	private final List<Step> steps = new ArrayList<>();
	private final Map<BlockPos, Integer> indexByWorld = new HashMap<>();
	private final boolean[] done;
	private int cursor = 0;
	private int placed = 0;
	/** Original block at every position we touched, in first-touch order. */
	private final LinkedHashMap<BlockPos, BlockState> originals = new LinkedHashMap<>();

	public BuildJob(BuildPlan plan, PlanTransform transform, boolean clearBox) {
		this.plan = plan;
		this.transform = transform;
		List<Step> all = new ArrayList<>();
		for (Map.Entry<BlockPos, BlockState> e : plan.blocks.entrySet())
			all.add(new Step(transform.toWorld(e.getKey()), e.getKey(), transform.toWorld(e.getValue())));
		if (clearBox) {
			for (int x = plan.min.getX(); x <= plan.max.getX(); x++)
				for (int y = Math.max(0, plan.min.getY()); y <= plan.max.getY(); y++)
					for (int z = plan.min.getZ(); z <= plan.max.getZ(); z++) {
						BlockPos local = new BlockPos(x, y, z);
						if (!plan.blocks.containsKey(local))
							all.add(new Step(transform.toWorld(local), local, Blocks.AIR.defaultBlockState()));
					}
		}
		all.sort(Comparator.comparingInt((Step s) -> phase(s.state)).thenComparingInt(s -> phase(s.state) == 0 ? -s.world.getY() : s.world.getY())
				.thenComparingInt(s -> s.world.getZ()).thenComparingInt(s -> (s.world.getZ() & 1) == 0 ? s.world.getX() : -s.world.getX()));
		steps.addAll(all);
		for (int i = 0; i < steps.size(); i++)
			indexByWorld.put(steps.get(i).world, i);
		done = new boolean[steps.size()];
	}

	static int phase(BlockState s) {
		Block b = s.getBlock();
		if (s.isAir())
			return 0;
		if (b instanceof LiquidBlock)
			return 5;
		if (b instanceof PistonBaseBlock || b instanceof ObserverBlock || b instanceof DispenserBlock || b instanceof HopperBlock || b instanceof NoteBlock || b instanceof TntBlock)
			return 4;
		if (b instanceof RedStoneWireBlock || b instanceof DiodeBlock || b instanceof RedstoneTorchBlock || b instanceof LeverBlock || b instanceof ButtonBlock
				|| b instanceof BasePressurePlateBlock || b instanceof BaseRailBlock || b instanceof TripWireHookBlock || s.is(Blocks.REDSTONE_BLOCK) || b instanceof DaylightDetectorBlock)
			return 3;
		if (!s.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))
			return 2;
		return 1;
	}

	/** Skips steps whose position already holds the wanted state. Returns the next step to place, or null when finished. */
	public @Nullable Step next(ServerLevel level) {
		int budget = 4096;
		while (cursor < steps.size() && budget-- > 0) {
			if (done[cursor]) {
				cursor++;
				continue;
			}
			Step s = steps.get(cursor);
			if (level.getBlockState(s.world).equals(s.state)) {
				done[cursor++] = true;
				continue;
			}
			return s;
		}
		return cursor < steps.size() ? steps.get(cursor) : null;
	}

	public boolean isFinished() {
		return cursor >= steps.size();
	}

	/** Places the given step (and the other half of a door / bed / tall plant right after it). */
	public void place(ServerLevel level, Step s) {
		setBlock(level, s);
		Step partner = partnerOf(s);
		if (partner != null)
			setBlock(level, partner);
		if (!s.state.isAir())
			level.playSound(null, s.world, s.state.getSoundType().getPlaceSound(), SoundSource.BLOCKS, 0.7f, 0.9f + level.getRandom().nextFloat() * 0.2f);
	}

	private void setBlock(ServerLevel level, Step s) {
		Integer idx = indexByWorld.get(s.world);
		if (idx != null && done[idx])
			return;
		originals.putIfAbsent(s.world, level.getBlockState(s.world));
		BlockState state = s.state;
		if (connectsToNeighbours(state))
			state = Block.updateFromNeighbourShapes(state, level, s.world); // like a player placing it: dust/fence/pane connections
		level.setBlock(s.world, state, Block.UPDATE_ALL);
		if (idx != null) {
			done[idx] = true;
			if (idx == cursor)
				cursor++;
		}
		placed++;
	}

	private @Nullable Step partnerOf(Step s) {
		BlockState st = s.state;
		BlockPos other = null;
		if (st.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF))
			other = st.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER ? s.world.above() : s.world.below();
		else if (st.getBlock() instanceof BedBlock && st.hasProperty(BlockStateProperties.BED_PART)) {
			Direction f = st.getValue(BlockStateProperties.HORIZONTAL_FACING);
			other = st.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT ? s.world.relative(f) : s.world.relative(f.getOpposite());
		}
		if (other == null)
			return null;
		Integer idx = indexByWorld.get(other);
		return idx == null || done[idx] ? null : steps.get(idx);
	}

	/** Blocks whose stored state depends on their neighbours (connections), recomputed on placement and at the end. */
	static boolean connectsToNeighbours(BlockState s) {
		Block b = s.getBlock();
		return b instanceof RedStoneWireBlock || b instanceof CrossCollisionBlock || b instanceof WallBlock || b instanceof StairBlock;
	}

	/** Final pass once everything is placed: fix connection shapes that changed because of later neighbours. */
	public void settle(ServerLevel level) {
		for (Step st : steps) {
			if (!connectsToNeighbours(st.state))
				continue;
			BlockState now = level.getBlockState(st.world);
			if (!now.is(st.state.getBlock()))
				continue;
			BlockState fixed = Block.updateFromNeighbourShapes(now, level, st.world);
			if (!fixed.equals(now))
				level.setBlock(st.world, fixed, Block.UPDATE_ALL);
		}
	}

	public int placedCount() {
		return placed;
	}

	public int totalSteps() {
		return steps.size();
	}

	public int progressPercent() {
		int d = 0;
		for (boolean b : done)
			if (b)
				d++;
		return steps.isEmpty() ? 100 : d * 100 / steps.size();
	}

	/** World position -> original state, for undo. Includes positions changed while testing if recorded with {@link #remember}. */
	public LinkedHashMap<BlockPos, BlockState> originals() {
		return originals;
	}

	public void remember(BlockPos world, BlockState original) {
		originals.putIfAbsent(world.immutable(), original);
	}

	public List<Step> steps() {
		return steps;
	}

	/** Puts the original blocks back, attachments first (reverse placement order), without drops. */
	public static int restore(ServerLevel level, LinkedHashMap<BlockPos, BlockState> originals) {
		List<Map.Entry<BlockPos, BlockState>> list = new ArrayList<>(originals.entrySet());
		// first remove what we placed (top-down) so nothing pops off, then put originals back bottom-up
		list.sort(Comparator.comparingInt((Map.Entry<BlockPos, BlockState> e) -> -e.getKey().getY()));
		for (Map.Entry<BlockPos, BlockState> e : list)
			level.setBlock(e.getKey(), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_SUPPRESS_DROPS);
		list.sort(Comparator.comparingInt((Map.Entry<BlockPos, BlockState> e) -> phase(e.getValue())).thenComparingInt(e -> e.getKey().getY()));
		for (Map.Entry<BlockPos, BlockState> e : list)
			level.setBlock(e.getKey(), e.getValue(), Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS);
		return list.size();
	}
}
