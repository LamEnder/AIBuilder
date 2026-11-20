package net.mcreator.aibuilder.builder.goals;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.builder.llm.ModelStatus;
import net.mcreator.aibuilder.entity.JenEntity;

import org.jspecify.annotations.Nullable;

import java.util.EnumSet;
import java.util.List;

/**
 * What Jen does while her model is offline and she has nothing to build ({@link ModelStatus#fallbackActive()}):
 * stays near her owner and looks at nearby players, carries dropped items near the owner into the nearest chest
 * or barrel with room, and puts torches on dark spots near the owner where mobs could spawn.
 * In "stay" mode she only looks around. Never runs during a benchmark or training-data run.
 */
public class JenIdleGoal extends Goal {
	private enum Task {
		NONE, TORCH, FETCH, DELIVER
	}

	private static final int OWNER_RANGE = 24;
	private static final int ITEM_RADIUS = 10;
	private static final int CHEST_RADIUS = 16;
	private static final int TORCH_RADIUS = 8;
	private static final int TORCH_COOLDOWN = 200;

	private final JenEntity jen;
	private @Nullable ServerPlayer owner;
	private Task task = Task.NONE;
	private @Nullable BlockPos torchPos;
	private @Nullable ItemEntity item;
	private @Nullable BlockPos chestPos;
	private ItemStack carried = ItemStack.EMPTY;
	private int taskTicks, scanCooldown, torchCooldown, repath;

	public JenIdleGoal(JenEntity jen) {
		this.jen = jen;
		setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK));
	}

	private @Nullable ServerPlayer findOwner() {
		if (!(jen.level() instanceof ServerLevel level) || !ModelStatus.fallbackActive())
			return null;
		BuilderManager.Session s = BuilderManager.existingSession(jen);
		if (s == null || s.state() != BuilderManager.State.IDLE || s.ownerId() == null)
			return null;
		ServerPlayer p = level.getServer().getPlayerList().getPlayer(s.ownerId());
		return p != null && p.level() == level && !p.isSpectator() && jen.distanceToSqr(p) <= OWNER_RANGE * OWNER_RANGE ? p : null;
	}

	private boolean following() {
		BuilderManager.Session s = BuilderManager.existingSession(jen);
		return s != null && s.follow();
	}

	@Override
	public boolean canUse() {
		owner = findOwner();
		return owner != null;
	}

	@Override
	public boolean canContinueToUse() {
		ServerPlayer o = findOwner();
		return o != null && o == owner;
	}

	@Override
	public boolean requiresUpdateEveryTick() {
		return true;
	}

	@Override
	public void start() {
		task = Task.NONE;
		scanCooldown = 0;
		repath = 0;
	}

	@Override
	public void stop() {
		dropCarried();
		task = Task.NONE;
		item = null;
		torchPos = null;
		chestPos = null;
		owner = null;
		jen.getNavigation().stop();
		jen.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
	}

	@Override
	public void tick() {
		if (owner == null || !(jen.level() instanceof ServerLevel level))
			return;
		if (torchCooldown > 0)
			torchCooldown--;
		switch (task) {
			case TORCH -> tickTorch(level);
			case FETCH -> tickFetch(level);
			case DELIVER -> tickDeliver(level);
			case NONE -> {
				if (--scanCooldown <= 0) {
					scanCooldown = 20;
					if (following())
						pickTask(level);
				}
				if (task == Task.NONE)
					stayNearAndLook(level);
			}
		}
	}

	// ------------------------------------------------------------------ choosing what to do

	private void pickTask(ServerLevel level) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		if (cfg.idleTidyItems) {
			List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, new AABB(owner.blockPosition()).inflate(ITEM_RADIUS),
					e -> e.isAlive() && !e.hasPickUpDelay() && e.getAge() > 100 && !e.isInWater() && !e.isInLava());
			drops.sort((a, b) -> Double.compare(jen.distanceToSqr(a), jen.distanceToSqr(b)));
			for (ItemEntity e : drops) {
				BlockPos chest = findChest(level, e.blockPosition(), e.getItem());
				if (chest != null) {
					item = e;
					chestPos = chest;
					begin(Task.FETCH);
					return;
				}
			}
		}
		if (cfg.idleLightDarkSpots && torchCooldown <= 0) {
			BlockPos spot = findDarkSpot(level);
			if (spot != null) {
				torchPos = spot;
				jen.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.TORCH));
				begin(Task.TORCH);
			}
		}
	}

	private void begin(Task t) {
		task = t;
		taskTicks = 0;
		repath = 0;
	}

	private void done() {
		task = Task.NONE;
		item = null;
		torchPos = null;
		chestPos = null;
		jen.getNavigation().stop();
		jen.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
	}

	/** Keeps within ~5 blocks of the owner (when following) and looks at the nearest player, the owner first. */
	private void stayNearAndLook(ServerLevel level) {
		if (following() && --repath <= 0) {
			repath = 10;
			if (jen.distanceToSqr(owner) > 5 * 5)
				jen.getNavigation().moveTo(owner, 1.0);
			else if (jen.distanceToSqr(owner) < 3 * 3)
				jen.getNavigation().stop();
		}
		Player look = jen.distanceToSqr(owner) <= 8 * 8 ? owner : level.getNearestPlayer(jen, 8);
		if (look != null)
			jen.getLookControl().setLookAt(look, 10.0F, jen.getMaxHeadXRot());
	}

	private void moveTowards(Vec3 target) {
		if (--repath <= 0) {
			repath = 10;
			jen.getNavigation().moveTo(target.x, target.y, target.z, 1.0);
		}
		jen.getLookControl().setLookAt(target.x, target.y, target.z);
	}

	// ------------------------------------------------------------------ torches

	private void tickTorch(ServerLevel level) {
		if (torchPos == null || ++taskTicks > 200 || !isDarkSpot(level, torchPos)) {
			done();
			return;
		}
		Vec3 c = Vec3.atCenterOf(torchPos);
		if (jen.getEyePosition().distanceTo(c) <= AIBuilderConfig.get().reach) {
			BlockState torch = Blocks.TORCH.defaultBlockState();
			level.setBlock(torchPos, torch, Block.UPDATE_ALL);
			level.playSound(null, torchPos, torch.getSoundType().getPlaceSound(), SoundSource.BLOCKS, 1.0F, 1.0F);
			jen.swing(InteractionHand.MAIN_HAND);
			torchCooldown = TORCH_COOLDOWN;
			done();
		} else {
			moveTowards(c);
		}
	}

	/** A few random spots around the owner; returns the nearest one where a mob could spawn in the dark. */
	private @Nullable BlockPos findDarkSpot(ServerLevel level) {
		BlockPos base = owner.blockPosition();
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		for (int i = 0; i < 48; i++) {
			BlockPos p = base.offset(jen.getRandom().nextInt(TORCH_RADIUS * 2 + 1) - TORCH_RADIUS, jen.getRandom().nextInt(7) - 3,
					jen.getRandom().nextInt(TORCH_RADIUS * 2 + 1) - TORCH_RADIUS);
			if (p.distSqr(base) < 4 || !isDarkSpot(level, p))
				continue;
			double d = jen.distanceToSqr(Vec3.atCenterOf(p));
			if (d < bestDist) {
				bestDist = d;
				best = p;
			}
		}
		return best;
	}

	/** Empty air on solid ground, no block light at all, and dark right now (caves, indoors, night). */
	private static boolean isDarkSpot(ServerLevel level, BlockPos p) {
		if (!level.isLoaded(p) || !level.getBlockState(p).isAir() || !level.getFluidState(p).isEmpty())
			return false;
		BlockPos below = p.below();
		return level.getBlockState(below).isFaceSturdy(level, below, Direction.UP) && Blocks.TORCH.defaultBlockState().canSurvive(level, p)
				&& level.getBrightness(LightLayer.BLOCK, p) == 0 && level.getMaxLocalRawBrightness(p) <= 7;
	}

	// ------------------------------------------------------------------ tidying

	private void tickFetch(ServerLevel level) {
		if (item == null || !item.isAlive() || ++taskTicks > 200) {
			done();
			return;
		}
		if (jen.distanceToSqr(item) < 1.5 * 1.5) {
			carried = item.getItem().copy();
			item.discard();
			item = null;
			jen.setItemSlot(EquipmentSlot.MAINHAND, carried.copyWithCount(1));
			begin(Task.DELIVER);
		} else {
			moveTowards(item.position());
		}
	}

	private void tickDeliver(ServerLevel level) {
		if (chestPos == null || carried.isEmpty()) {
			done();
			return;
		}
		if (++taskTicks > 300) {
			dropCarried();
			done();
			return;
		}
		Vec3 c = Vec3.atCenterOf(chestPos);
		if (jen.position().distanceToSqr(c) < 2.5 * 2.5) {
			Container container = HopperBlockEntity.getContainerAt(level, chestPos);
			if (container != null) {
				ItemStack left = HopperBlockEntity.addItem(null, container, carried, Direction.UP);
				carried = ItemStack.EMPTY;
				if (!left.isEmpty())
					jen.spawnAtLocation(level, left);
				jen.swing(InteractionHand.MAIN_HAND);
			} else {
				dropCarried();
			}
			done();
		} else {
			moveTowards(c);
		}
	}

	private void dropCarried() {
		if (!carried.isEmpty() && jen.level() instanceof ServerLevel level)
			jen.spawnAtLocation(level, carried);
		carried = ItemStack.EMPTY;
	}

	/** Nearest chest or barrel within CHEST_RADIUS of {@code near} that can take at least part of {@code stack}. */
	private static @Nullable BlockPos findChest(ServerLevel level, BlockPos near, ItemStack stack) {
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		int r2 = CHEST_RADIUS * CHEST_RADIUS;
		for (int cx = (near.getX() - CHEST_RADIUS) >> 4; cx <= (near.getX() + CHEST_RADIUS) >> 4; cx++) {
			for (int cz = (near.getZ() - CHEST_RADIUS) >> 4; cz <= (near.getZ() + CHEST_RADIUS) >> 4; cz++) {
				if (!level.isLoaded(new BlockPos(cx << 4, near.getY(), cz << 4)))
					continue;
				for (BlockEntity be : level.getChunk(cx, cz).getBlockEntities().values()) {
					if (!(be instanceof ChestBlockEntity || be instanceof BarrelBlockEntity))
						continue;
					BlockPos p = be.getBlockPos();
					double d = p.distSqr(near);
					if (d > r2 || d >= bestDist)
						continue;
					Container c = HopperBlockEntity.getContainerAt(level, p);
					if (c != null && canAccept(c, stack)) {
						bestDist = d;
						best = p;
					}
				}
			}
		}
		return best;
	}

	private static boolean canAccept(Container c, ItemStack stack) {
		for (int i = 0; i < c.getContainerSize(); i++) {
			ItemStack s = c.getItem(i);
			if (s.isEmpty() ? c.canPlaceItem(i, stack)
					: ItemStack.isSameItemSameComponents(s, stack) && s.getCount() < Math.min(s.getMaxStackSize(), c.getMaxStackSize(s)))
				return true;
		}
		return false;
	}
}
