package net.mcreator.aibuilder.builder.goals;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.goal.Goal;

import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.entity.JenEntity;

import org.jspecify.annotations.Nullable;

import java.util.EnumSet;

/** Jen follows her owner around while idle (toggle by right-clicking her or "jen stay" / "jen follow"). */
public class JenFollowOwnerGoal extends Goal {
	private final JenEntity jen;
	private @Nullable ServerPlayer owner;
	private int repathTimer;

	public JenFollowOwnerGoal(JenEntity jen) {
		this.jen = jen;
		setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK));
	}

	private @Nullable ServerPlayer findOwner() {
		if (!(jen.level() instanceof ServerLevel level))
			return null;
		BuilderManager.Session s = BuilderManager.existingSession(jen);
		if (s == null || !s.follow() || s.state() == BuilderManager.State.BUILDING || s.ownerId() == null)
			return null;
		ServerPlayer p = level.getServer().getPlayerList().getPlayer(s.ownerId());
		return p != null && p.level() == level && !p.isSpectator() ? p : null;
	}

	@Override
	public boolean canUse() {
		owner = findOwner();
		return owner != null && jen.distanceToSqr(owner) > 8 * 8;
	}

	@Override
	public boolean canContinueToUse() {
		ServerPlayer o = findOwner();
		return o != null && o == owner && jen.distanceToSqr(o) > 3 * 3;
	}

	@Override
	public void start() {
		repathTimer = 0;
	}

	@Override
	public void stop() {
		owner = null;
		jen.getNavigation().stop();
	}

	@Override
	public void tick() {
		if (owner == null)
			return;
		jen.getLookControl().setLookAt(owner, 10.0F, jen.getMaxHeadXRot());
		if (--repathTimer > 0)
			return;
		repathTimer = 10;
		if (jen.distanceToSqr(owner) > 32 * 32) {
			jen.teleportTo(owner.getX(), owner.getY(), owner.getZ());
			jen.getNavigation().stop();
		} else {
			jen.getNavigation().moveTo(owner, 1.1);
		}
	}
}
