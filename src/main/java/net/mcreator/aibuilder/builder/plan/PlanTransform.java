package net.mcreator.aibuilder.builder.plan;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Map;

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

	/**
	 * Places {@code plan} relative to an existing build's world bounding box ({@code targetMin}..{@code targetMax}), aligned with
	 * {@code targetFacing}. {@code place}: {@code next_to}, {@code in_front}, {@code behind}, {@code left}, {@code right},
	 * {@code north}, {@code south}, {@code east}, {@code west}, or {@code on_top}. {@code gap}: air blocks between the boxes
	 * (0 = flush/adjacent). Picks a non-overlapping side against {@code occupied} when possible.
	 */
	public static PlanTransform relativeTo(BuildPlan plan, BlockPos targetMin, BlockPos targetMax, Direction targetFacing, String place, int gap,
			List<BlockPos[]> occupied) {
		Rotation rot = rotationFor(targetFacing);
		BlockPos a = plan.min.rotate(rot), b = plan.max.rotate(rot);
		int minX = Math.min(a.getX(), b.getX()), maxX = Math.max(a.getX(), b.getX());
		int minY = Math.min(a.getY(), b.getY()), maxY = Math.max(a.getY(), b.getY());
		int minZ = Math.min(a.getZ(), b.getZ()), maxZ = Math.max(a.getZ(), b.getZ());
		int tCx = Math.floorDiv(targetMin.getX() + targetMax.getX(), 2);
		int tCz = Math.floorDiv(targetMin.getZ() + targetMax.getZ(), 2);
		int pCx = Math.floorDiv(minX + maxX, 2);
		int pCz = Math.floorDiv(minZ + maxZ, 2);
		if ("on_top".equals(place))
			return new PlanTransform(rot, new BlockPos(tCx - pCx, targetMax.getY() + 1 - minY, tCz - pCz));
		List<Direction> sides = switch (place) {
			case "north" -> List.of(Direction.NORTH);
			case "south" -> List.of(Direction.SOUTH);
			case "east" -> List.of(Direction.EAST);
			case "west" -> List.of(Direction.WEST);
			case "behind" -> List.of(targetFacing);
			case "in_front" -> List.of(targetFacing.getOpposite());
			case "right" -> List.of(targetFacing.getClockWise());
			case "left" -> List.of(targetFacing.getCounterClockWise());
			default -> List.of(targetFacing.getClockWise(), targetFacing.getCounterClockWise(), targetFacing, targetFacing.getOpposite());
		};
		int offY = targetMin.getY() - minY;
		BlockPos fallback = null;
		for (int push = 0; push <= 4; push++) {
			int extra = push == 0 ? 0 : push * (Math.max(maxX - minX, maxZ - minZ) + 2 + gap);
			for (Direction side : sides) {
				int offX, offZ;
				switch (side) {
					case EAST -> {
						offX = targetMax.getX() + 1 + gap + extra - minX;
						offZ = tCz - pCz;
					}
					case WEST -> {
						offX = targetMin.getX() - 1 - gap - extra - maxX;
						offZ = tCz - pCz;
					}
					case SOUTH -> {
						offZ = targetMax.getZ() + 1 + gap + extra - minZ;
						offX = tCx - pCx;
					}
					default -> {
						offZ = targetMin.getZ() - 1 - gap - extra - maxZ;
						offX = tCx - pCx;
					}
				}
				BlockPos off = new BlockPos(offX, offY, offZ);
				if (fallback == null)
					fallback = off;
				if (!overlapsAny(minX + offX, minY + offY, minZ + offZ, maxX + offX, maxY + offY, maxZ + offZ, occupied))
					return new PlanTransform(rot, off);
			}
		}
		return new PlanTransform(rot, fallback);
	}

	private static boolean overlapsAny(int ax0, int ay0, int az0, int ax1, int ay1, int az1, List<BlockPos[]> occupied) {
		for (BlockPos[] box : occupied) {
			BlockPos b0 = box[0], b1 = box[1];
			if (ax0 <= b1.getX() && ax1 >= b0.getX() && ay0 <= b1.getY() && ay1 >= b0.getY() && az0 <= b1.getZ() && az1 >= b0.getZ())
				return true;
		}
		return false;
	}

	/** World-space bounding box {min, max} of the non-air blocks of {@code plan} placed with {@code transform}. */
	public static BlockPos[] worldBounds(BuildPlan plan, PlanTransform transform) {
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (Map.Entry<BlockPos, BlockState> e : plan.blocks.entrySet()) {
			if (e.getValue().isAir())
				continue;
			BlockPos w = transform.toWorld(e.getKey());
			minX = Math.min(minX, w.getX());
			minY = Math.min(minY, w.getY());
			minZ = Math.min(minZ, w.getZ());
			maxX = Math.max(maxX, w.getX());
			maxY = Math.max(maxY, w.getY());
			maxZ = Math.max(maxZ, w.getZ());
		}
		if (minX == Integer.MAX_VALUE) {
			BlockPos a = transform.toWorld(plan.min), b = transform.toWorld(plan.max);
			return new BlockPos[]{
					new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ())),
					new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()))
			};
		}
		return new BlockPos[]{new BlockPos(minX, minY, minZ), new BlockPos(maxX, maxY, maxZ)};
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
