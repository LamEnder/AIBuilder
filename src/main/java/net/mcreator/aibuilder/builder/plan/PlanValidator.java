package net.mcreator.aibuilder.builder.plan;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Static checks on a plan, done before anything is placed. These catch the most common reasons
 * model-designed redstone fails: components with nothing to stand on or hang on pop off as items.
 */
public final class PlanValidator {
	private PlanValidator() {
	}

	public record Result(List<String> errors, List<String> warnings) {
		public boolean ok() {
			return errors.isEmpty();
		}
	}

	public static Result validate(BuildPlan plan) {
		List<String> errors = new ArrayList<>();
		List<String> warnings = new ArrayList<>();
		Map<BlockPos, BlockState> m = plan.blocks;

		for (Map.Entry<BlockPos, BlockState> e : m.entrySet()) {
			BlockPos p = e.getKey();
			BlockState s = e.getValue();
			Block b = s.getBlock();
			String id = describe(s);

			if (b instanceof RedStoneWireBlock) {
				BlockState below = at(m, p.below());
				if (!(below.getBlock() instanceof HopperBlock) && !sturdy(m, p.below(), Direction.UP))
					errors.add(id + " at " + str(p) + " has no solid block under it (" + describe(below) + "). Put a solid block at " + str(p.below()) + ".");
			} else if (b instanceof DiodeBlock || b instanceof BasePressurePlateBlock || b instanceof BaseRailBlock || b instanceof CarpetBlock) {
				if (!sturdy(m, p.below(), Direction.UP))
					errors.add(id + " at " + str(p) + " needs a solid block under it at " + str(p.below()) + ".");
			} else if (b instanceof WallTorchBlock || b instanceof RedstoneWallTorchBlock || b instanceof LadderBlock) {
				Direction f = s.getValue(BlockStateProperties.HORIZONTAL_FACING);
				BlockPos support = p.relative(f.getOpposite());
				if (!sturdy(m, support, f))
					errors.add(id + " at " + str(p) + " (facing=" + f.getSerializedName() + ") must hang on a solid block at " + str(support) + " but there is " + describe(at(m, support)) + ".");
			} else if (b instanceof BaseTorchBlock) {
				if (!sturdy(m, p.below(), Direction.UP))
					errors.add(id + " at " + str(p) + " needs a solid block under it at " + str(p.below()) + " (or use the wall torch variant).");
			} else if (b instanceof FaceAttachedHorizontalDirectionalBlock) {
				AttachFace face = s.getValue(BlockStateProperties.ATTACH_FACE);
				Direction f = s.getValue(BlockStateProperties.HORIZONTAL_FACING);
				BlockPos support;
				Direction side;
				switch (face) {
					case FLOOR -> {
						support = p.below();
						side = Direction.UP;
					}
					case CEILING -> {
						support = p.above();
						side = Direction.DOWN;
					}
					default -> {
						support = p.relative(f.getOpposite());
						side = f;
					}
				}
				if (!sturdy(m, support, side))
					errors.add(id + " at " + str(p) + " (face=" + face.getSerializedName() + ") must be attached to a solid block at " + str(support) + " but there is " + describe(at(m, support)) + ".");
			} else if (b instanceof DoorBlock && s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER) {
				if (!sturdy(m, p.below(), Direction.UP))
					warnings.add(id + " at " + str(p) + " has no solid block under it.");
			}
		}

		if (plan.isRedstone() && plan.tests.isEmpty())
			warnings.add("This is a redstone build but the plan has no tests, so it cannot be verified.");
		for (BuildPlan.Test t : plan.tests) {
			if (t.actionPos() == null)
				continue;
			BlockState s = at(m, t.actionPos());
			if (t.actionType().equals("toggle_lever") && !(s.getBlock() instanceof LeverBlock))
				errors.add("Test \"" + t.name() + "\" toggles a lever at " + str(t.actionPos()) + " but there is " + describe(s) + " there.");
			if (t.actionType().equals("press_button") && !(s.getBlock() instanceof ButtonBlock))
				errors.add("Test \"" + t.name() + "\" presses a button at " + str(t.actionPos()) + " but there is " + describe(s) + " there.");
		}
		return new Result(errors, warnings);
	}

	public static boolean isRedstoneComponent(BlockState s) {
		Block b = s.getBlock();
		return b instanceof RedStoneWireBlock || b instanceof DiodeBlock || b instanceof RedstoneTorchBlock || b instanceof LeverBlock || b instanceof ButtonBlock
				|| b instanceof PistonBaseBlock || b instanceof ObserverBlock || b instanceof BasePressurePlateBlock || b instanceof RedstoneLampBlock
				|| s.is(Blocks.REDSTONE_BLOCK) || b instanceof DispenserBlock || b instanceof NoteBlock || b instanceof TargetBlock;
	}

	/** Blocks outside the plan: below ground level we assume solid ground, above it air. */
	static BlockState at(Map<BlockPos, BlockState> m, BlockPos p) {
		BlockState s = m.get(p);
		if (s != null)
			return s;
		return p.getY() < 0 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
	}

	private static boolean sturdy(Map<BlockPos, BlockState> m, BlockPos p, Direction face) {
		return at(m, p).isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, face);
	}

	public static String str(BlockPos p) {
		return "[" + p.getX() + "," + p.getY() + "," + p.getZ() + "]";
	}

	public static String describe(BlockState s) {
		return s.toString().replace("Block{", "").replace("}", "");
	}
}
