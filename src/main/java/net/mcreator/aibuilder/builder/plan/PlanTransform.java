package net.mcreator.aibuilder.builder.plan;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Maps the plan's canonical frame (front = south, player looking north) into the world:
 * rotate so the front faces the player, then translate in front of them.
 */
public record PlanTransform(Rotation rotation, BlockPos offset) {

	public static Rotation rotationFor(Direction playerFacing) {
		return switch (playerFacing) {
			case EAST -> Rotation.CLOCKWISE_90;
			case SOUTH -> Rotation.CLOCKWISE_180;
			case WEST -> Rotation.COUNTERCLOCKWISE_90;
			default -> Rotation.NONE;
		};
	}

	/** Places the plan so its near edge is {@code distance} blocks in front of the player, centred on them, y=0 at their feet. */
	public static PlanTransform inFrontOf(BuildPlan plan, BlockPos playerFeet, Direction facing, int distance) {
		return inFrontOf(plan, playerFeet, facing, distance, Rotation.NONE);
	}

	/** "none", "clockwise_90"/"right", "180", "counterclockwise_90"/"left" (extra turn of the design before placing it). */
	public static Rotation parseRotation(String r) {
		return PlanParser.rotation(r == null ? "none" : r);
	}

	/** Same, with an extra rotation of the design itself (e.g. to turn a schematic whose front isn't its south side). */
	public static PlanTransform inFrontOf(BuildPlan plan, BlockPos playerFeet, Direction facing, int distance, Rotation extra) {
		Rotation rot = extra.getRotated(rotationFor(facing));
		BlockPos a = plan.min.rotate(rot), b = plan.max.rotate(rot);
		int minX = Math.min(a.getX(), b.getX()), maxX = Math.max(a.getX(), b.getX());
		int minZ = Math.min(a.getZ(), b.getZ()), maxZ = Math.max(a.getZ(), b.getZ());
		int px = playerFeet.getX(), pz = playerFeet.getZ();
		int offX, offZ;
		if (facing.getStepX() != 0) {
			offX = facing.getStepX() > 0 ? px + distance - minX : px - distance - maxX;
			offZ = pz - Math.floorDiv(minZ + maxZ, 2);
		} else {
			offZ = facing.getStepZ() > 0 ? pz + distance - minZ : pz - distance - maxZ;
			offX = px - Math.floorDiv(minX + maxX, 2);
		}
		return new PlanTransform(rot, new BlockPos(offX, playerFeet.getY(), offZ));
	}

	public BlockPos toWorld(BlockPos local) {
		return local.rotate(rotation).offset(offset);
	}

	public BlockState toWorld(BlockState state) {
		return state.rotate(rotation);
	}

	/** Converts a world block state back into the canonical frame (for reporting to the model). */
	public BlockState toLocal(BlockState state) {
		Rotation inverse = switch (rotation) {
			case CLOCKWISE_90 -> Rotation.COUNTERCLOCKWISE_90;
			case COUNTERCLOCKWISE_90 -> Rotation.CLOCKWISE_90;
			default -> rotation;
		};
		return state.rotate(inverse);
	}
}
