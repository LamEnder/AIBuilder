package net.mcreator.aibuilder.builder.goals;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.BuildJob;
import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.entity.JenEntity;

import java.util.EnumSet;

/** Jen walks to each block of the current job and places it, layer by layer. */
public class JenBuildGoal extends Goal {
	private final JenEntity jen;
	private int cooldown;
	private int repathTimer;
	private int stuckTicks;
	private double lastDistance = Double.MAX_VALUE;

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
	}

	@Override
	public void stop() {
		jen.getNavigation().stop();
		jen.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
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

		boolean inReach = dist <= cfg.reach;
		if (!inReach) {
			if (dist < lastDistance - 0.25) {
				stuckTicks = 0;
				lastDistance = dist;
			} else {
				stuckTicks++;
			}
			if (--repathTimer <= 0) {
				repathTimer = 20;
				BlockPos goal = step.world();
				jen.getNavigation().moveTo(goal.getX() + 0.5, goal.getY(), goal.getZ() + 0.5, 1.0);
			}
			// can't get there (inside walls, high up...): place from where she is, like a builder with a long reach
			if (stuckTicks < 60)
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
				if (step == null || (!inReach && i > 0) || jen.getEyePosition().distanceTo(Vec3.atCenterOf(step.world())) > cfg.reach)
					break;
			}
			if (!step.state().isAir() && !step.state().getCollisionShape(level, step.world()).isEmpty()
					&& jen.getBoundingBox().intersects(new AABB(step.world()))) {
				// Jen is standing where the block goes: hop on top of it
				jen.teleportTo(jen.getX(), step.world().getY() + 1.0, jen.getZ());
			}
			jen.setItemSlot(EquipmentSlot.MAINHAND, step.state().isAir() ? ItemStack.EMPTY : new ItemStack(step.state().getBlock().asItem()));
			jen.swing(InteractionHand.MAIN_HAND);
			job.place(level, step);
		}
	}
}
