package net.mcreator.aibuilder.builder.goals;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.BuildJob;
import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.entity.JenEntity;

import java.util.EnumSet;

/**
 * Jen moves to each block of the current job and places it, layer by layer.
 * With flyWhileBuilding on (the default) she flies like a player in creative mode: she picks a free
 * spot of air next to the block (above it, beside it or below it) and hovers there, so overhangs,
 * ceilings, bridges and tall walls are as easy to reach as the ground floor. If her own build boxes
 * her in, she slips through blocks for a moment (phaseWhenStuck).
 */
public class JenBuildGoal extends Goal {
	private final JenEntity jen;
	private int cooldown;
	private int repathTimer;
	private int stuckTicks;
	private double lastDistance = Double.MAX_VALUE;

	// flight state
	private boolean flying;
	private BlockPos hoverFor;
	private Vec3 hoverSpot;

	public JenBuildGoal(JenEntity jen) {
		this.jen = jen;
		setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK, Flag.JUMP));
	}

	private BuildJob activeJob() {
		BuilderManager.Session s = BuilderManager.existingSession(jen);
		if (s == null || s.state() != BuilderManager.State.BUILDING)
			return null;
		return s.job();
	}

	@Override
	public boolean canUse() {
		return activeJob() != null;
	}

	@Override
	public boolean canContinueToUse() {
		return activeJob() != null;
	}

	@Override
	public boolean requiresUpdateEveryTick() {
		return true;
	}

	@Override
	public void start() {
		cooldown = 0;
		stuckTicks = 0;
		lastDistance = Double.MAX_VALUE;
		hoverFor = null;
		hoverSpot = null;
	}

	@Override
	public void stop() {
		jen.getNavigation().stop();
		jen.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
		land();
	}

	@Override
	public void tick() {
		BuildJob job = activeJob();
		if (job == null || !(jen.level() instanceof ServerLevel level))
			return;
		AIBuilderConfig cfg = AIBuilderConfig.get();
		BuildJob.Step step = job.next(level);
		if (step == null) {
			BuilderManager.Session s = BuilderManager.existingSession(jen);
			if (s != null)
				BuilderManager.onJobFinished(jen, s);
			return;
		}

		Vec3 target = Vec3.atCenterOf(step.world());
		double dist = jen.getEyePosition().distanceTo(target);
		jen.getLookControl().setLookAt(target.x, target.y, target.z);

		if (cfg.flyWhileBuilding)
			takeOff();
		else if (flying)
			land();

		boolean inReach = dist <= cfg.reach;
		if (flying) {
			// keep moving toward a good spot near the block even while placing, so she never drifts out of reach
			flyToward(level, step.world(), cfg);
		}
		if (!inReach) {
			if (dist < lastDistance - 0.25) {
				stuckTicks = 0;
				lastDistance = dist;
			} else {
				stuckTicks++;
			}
			if (!flying && --repathTimer <= 0) {
				repathTimer = 20;
				BlockPos goal = step.world();
				jen.getNavigation().moveTo(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5, 1.0);
			}
			if (flying && cfg.phaseWhenStuck && stuckTicks >= 20)
				jen.noPhysics = true; // boxed in by her own build: slip through it
			// still can't get there: place from where she is, like a builder with a long reach
			if (stuckTicks < (flying ? 80 : 60))
				return;
		}

		if (--cooldown > 0)
			return;
		cooldown = Math.max(1, cfg.ticksPerAction);
		stuckTicks = 0;
		lastDistance = Double.MAX_VALUE;

		for (int i = 0; i < Math.max(1, cfg.blocksPerAction); i++) {
			if (i > 0) {
				step = job.next(level);
				if (step == null || !inReach || jen.getEyePosition().distanceTo(Vec3.atCenterOf(step.world())) > cfg.reach)
					break;
			}
			if (!step.state().isAir() && !step.state().getCollisionShape(level, step.world()).isEmpty()
					&& jen.getBoundingBox().intersects(new AABB(step.world()))) {
				if (flying) {
					// she's hovering where the block goes: move straight to a free spot first
					hoverFor = null;
					Vec3 spot = findHoverSpot(level, step.world(), cfg);
					if (spot != null)
						jen.teleportTo(spot.x, spot.y, spot.z);
					else
						jen.noPhysics = true;
				} else {
					// standing where the block goes: hop on top of it
					jen.teleportTo(jen.getX(), step.world().getY() + 1.0, jen.getZ());
				}
			}
			jen.setItemSlot(EquipmentSlot.MAINHAND, step.state().isAir() ? ItemStack.EMPTY : new ItemStack(step.state().getBlock().asItem()));
			jen.swing(InteractionHand.MAIN_HAND);
			job.place(level, step);
		}
	}

	// ---------------------------------------------------------------- flight

	private void takeOff() {
		if (flying)
			return;
		flying = true;
		jen.getNavigation().stop();
		jen.setNoGravity(true);
		hoverFor = null;
		hoverSpot = null;
	}

	/** Back to walking. If she ended up inside blocks, put her on top of whatever is there. */
	private void land() {
		if (!flying)
			return;
		flying = false;
		jen.noPhysics = false;
		jen.setNoGravity(false);
		jen.resetFallDistance();
		hoverFor = null;
		hoverSpot = null;
		if (jen.level() instanceof ServerLevel level && !level.noCollision(jen)) {
			BlockPos p = jen.blockPosition();
			int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING, p.getX(), p.getZ());
			jen.teleportTo(jen.getX(), top, jen.getZ());
		}
	}

	/** Steers straight through the air toward a free spot within reach of the block. */
	private void flyToward(ServerLevel level, BlockPos block, AIBuilderConfig cfg) {
		Vec3 eyeOffset = new Vec3(0, jen.getEyeHeight(), 0);
		boolean spotGone = hoverSpot != null && !jen.noPhysics && !fits(level, hoverSpot);
		boolean spotTooFar = hoverSpot != null && hoverSpot.add(eyeOffset).distanceTo(Vec3.atCenterOf(block)) > cfg.reach - 0.5;
		if (hoverFor == null || spotGone || spotTooFar) {
			// keep the current spot if it still works for the next block: less flapping around
			hoverSpot = (hoverSpot != null && !spotGone && !spotTooFar) ? hoverSpot : findHoverSpot(level, block, cfg);
			hoverFor = block;
		}
		if (hoverSpot == null) {
			// nowhere free nearby: fly through to a spot right above the block
			hoverSpot = Vec3.atBottomCenterOf(block.above());
			jen.noPhysics = cfg.phaseWhenStuck;
		}

		Vec3 delta = hoverSpot.subtract(jen.position());
		double d = delta.length();
		if (d < 0.15) {
			jen.setDeltaMovement(Vec3.ZERO);
			if (jen.noPhysics && level.noCollision(jen))
				jen.noPhysics = false; // out of the blocks again
			return;
		}
		double speed = Math.min(Math.max(0.1, cfg.flySpeed), d);
		jen.setDeltaMovement(delta.scale(speed / d));
		jen.resetFallDistance();
		if (jen.noPhysics && level.noCollision(jen) && d < 1.5)
			jen.noPhysics = false;
	}

	/**
	 * Finds where Jen's feet should be to place the given block: a 1x2 pocket of air next to it,
	 * preferring spots above it (looking down, like a player building), then beside it, then below it,
	 * and closest to where she is now.
	 */
	private Vec3 findHoverSpot(ServerLevel level, BlockPos block, AIBuilderConfig cfg) {
		Vec3 center = Vec3.atCenterOf(block);
		Vec3 best = null;
		double bestScore = Double.MAX_VALUE;
		double reach = Math.max(2.0, cfg.reach - 0.5);
		int r = 2;
		for (int dy = -3; dy <= 2; dy++) {
			for (int dx = -r; dx <= r; dx++) {
				for (int dz = -r; dz <= r; dz++) {
					if (dx == 0 && dz == 0 && dy >= -2 && dy <= 0)
						continue; // her body would cover the block
					Vec3 feet = Vec3.atBottomCenterOf(block.offset(dx, dy, dz));
					if (feet.add(0, jen.getEyeHeight(), 0).distanceTo(center) > reach)
						continue;
					if (!fits(level, feet))
						continue;
					double score = jen.position().distanceToSqr(feet);
					if (dy >= 1)
						score -= 4; // from above is the most natural
					else if (dy < -1)
						score += 3; // from below is the last resort
					if (score < bestScore) {
						bestScore = score;
						best = feet;
					}
				}
			}
		}
		return best;
	}

	private boolean fits(ServerLevel level, Vec3 feet) {
		return level.noCollision(jen, jen.getDimensions(jen.getPose()).makeBoundingBox(feet).deflate(0.02));
	}
}
