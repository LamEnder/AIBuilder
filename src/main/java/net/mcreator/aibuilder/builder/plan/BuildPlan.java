package net.mcreator.aibuilder.builder.plan;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A parsed build plan in the canonical frame (+x east, +y up, +z south, y=0 = ground level, front = south).
 * {@link #blocks} contains every position the plan explicitly sets (including explicit air).
 */
public final class BuildPlan {
	public final String name;
	public final String design;
	public final Map<BlockPos, BlockState> blocks;
	public final List<Test> tests;
	/** The JSON the model produced (used for edit/repair conversations). */
	public final String json;
	public final BlockPos min;
	public final BlockPos max;

	public BuildPlan(String name, String design, LinkedHashMap<BlockPos, BlockState> blocks, List<Test> tests, String json) {
		this.name = name;
		this.design = design;
		this.blocks = blocks;
		this.tests = tests;
		this.json = json;
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (BlockPos p : blocks.keySet()) {
			minX = Math.min(minX, p.getX());
			minY = Math.min(minY, p.getY());
			minZ = Math.min(minZ, p.getZ());
			maxX = Math.max(maxX, p.getX());
			maxY = Math.max(maxY, p.getY());
			maxZ = Math.max(maxZ, p.getZ());
		}
		if (blocks.isEmpty()) {
			minX = minY = minZ = maxX = maxY = maxZ = 0;
		}
		this.min = new BlockPos(minX, minY, minZ);
		this.max = new BlockPos(maxX, maxY, maxZ);
	}

	public int sizeX() {
		return max.getX() - min.getX() + 1;
	}

	public int sizeY() {
		return max.getY() - min.getY() + 1;
	}

	public int sizeZ() {
		return max.getZ() - min.getZ() + 1;
	}

	public boolean isRedstone() {
		for (BlockState s : blocks.values())
			if (PlanValidator.isRedstoneComponent(s))
				return true;
		return false;
	}

	/** A redstone test: do an action, wait, then check expectations. */
	public record Test(String name, String actionType, @Nullable BlockPos actionPos, int waitTicks, List<Expectation> expect) {
	}

	/**
	 * One expectation. Exactly one of (property+equals), block, powered is used.
	 */
	public record Expectation(BlockPos pos, @Nullable String property, @Nullable String equals, @Nullable String block, @Nullable Boolean powered) {
		public String describe() {
			String p = "[" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "]";
			if (property != null)
				return p + " " + property + "=" + equals;
			if (block != null)
				return p + " is " + block;
			return p + (Boolean.TRUE.equals(powered) ? " is powered" : " is not powered");
		}
	}
}
