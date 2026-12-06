package net.mcreator.aibuilder.builder;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.entity.living.LivingIncomingDamageEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;

import net.mcreator.aibuilder.builder.goals.JenBuildGoal;
import net.mcreator.aibuilder.builder.goals.JenFollowOwnerGoal;
import net.mcreator.aibuilder.builder.talk.TalkManager;
import net.mcreator.aibuilder.entity.JenEntity;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Glue between the game and the builder. Kept outside the MCreator-generated Jen class so the
 * Jen element can still be edited and regenerated in MCreator.
 */
@EventBusSubscriber
public final class AIBuilderEvents {
	private AIBuilderEvents() {
	}

	@SubscribeEvent
	public static void onJoin(EntityJoinLevelEvent event) {
		if (event.getLevel().isClientSide() || !(event.getEntity() instanceof JenEntity jen) || !(event.getLevel() instanceof ServerLevel level))
			return;
		if (AIBuilderConfig.get().singleJen && !enforceSingleJen(event, jen, level))
			return;
		// she only flies while building; a world saved mid-build must not leave her floating
		jen.setNoGravity(false);
		jen.noPhysics = false;
		if (jen.goalSelector.getAvailableGoals().stream().anyMatch(g -> g.getGoal() instanceof JenBuildGoal))
			return;
		// highest priority (0) so building wins over wandering; follow only runs while idle
		jen.goalSelector.addGoal(0, new JenBuildGoal(jen));
		jen.goalSelector.addGoal(0, new JenFollowOwnerGoal(jen));
		// offline fallback: only active while the model is unreachable and she has nothing to build
		jen.goalSelector.addGoal(0, new net.mcreator.aibuilder.builder.goals.JenIdleGoal(jen));
		BuilderManager.session(jen);
	}

	/**
	 * One Jen per world. The first Jen becomes "the" Jen (stored in {@link JenRegistry});
	 * new spawns are cancelled (if she is loaded nearby she walks over / is teleported to the spawn spot instead)
	 * and duplicates from older saves are removed when their chunk loads. Returns false if this Jen was rejected.
	 */
	private static boolean enforceSingleJen(EntityJoinLevelEvent event, JenEntity jen, ServerLevel level) {
		JenRegistry reg = JenRegistry.get(level.getServer());
		if (reg.jenId() == null) {
			reg.adopt(jen);
			return true;
		}
		if (reg.isTheJen(jen)) {
			reg.remember(jen);
			return true;
		}
		event.setCanceled(true);
		if (event.loadedFromDisk())
			return false; // leftover duplicate from before the limit existed: drop it silently
		Player spawner = level.getNearestPlayer(jen, 16);
		JenEntity existing = reg.findLoaded(level.getServer());
		if (existing != null && existing.level() == level) {
			existing.teleportTo(jen.getX(), jen.getY(), jen.getZ());
			existing.getNavigation().stop();
			if (spawner instanceof ServerPlayer sp)
				BuilderManager.say(sp, "There can only be one Jen - I came over instead!");
		} else if (spawner instanceof ServerPlayer sp) {
			sp.sendSystemMessage(net.minecraft.network.chat.Component.literal("[AIBuilder] Jen already exists at " + reg.describeLocation()
					+ ". Use /aibuild come to call her.").withStyle(net.minecraft.ChatFormatting.YELLOW));
		}
		return false;
	}

	@SubscribeEvent
	public static void onLeave(EntityLeaveLevelEvent event) {
		if (event.getLevel().isClientSide() || !(event.getEntity() instanceof JenEntity jen) || !(event.getLevel() instanceof ServerLevel level))
			return;
		JenRegistry reg = JenRegistry.get(level.getServer());
		if (!reg.isTheJen(jen))
			return;
		Entity.RemovalReason reason = jen.getRemovalReason();
		if (reason != null && reason.shouldDestroy())
			reg.clear(); // killed or discarded: a new Jen may be spawned
		else
			reg.remember(jen); // unloaded or changed dimension: remember where she is
	}

	/** Jen sometimes has to stand inside her own build: no suffocation or drowning for her. */
	@SubscribeEvent
	public static void onJenDamaged(LivingIncomingDamageEvent event) {
		if (event.getEntity() instanceof JenEntity && (event.getSource().is(net.minecraft.world.damagesource.DamageTypes.IN_WALL)
				|| event.getSource().is(net.minecraft.tags.DamageTypeTags.IS_DROWNING)))
			event.setCanceled(true);
	}

	@SubscribeEvent
	public static void onInteract(PlayerInteractEvent.EntityInteract event) {
		if (event.getLevel().isClientSide() || event.getHand() != InteractionHand.MAIN_HAND || !(event.getTarget() instanceof JenEntity jen)
				|| !(event.getEntity() instanceof ServerPlayer player))
			return;
		Optional<UUID> owner = BuilderManager.ownerOf(jen);
		if (owner.isEmpty()) {
			BuilderManager.setOwner(jen, player);
			BuilderManager.say(player, "I'm your builder now! Use /aibuild <what to build>, or start a chat message with \"" + AIBuilderConfig.get().chatTrigger + "\".");
		} else if (owner.get().equals(player.getUUID())) {
			BuilderManager.Session s = BuilderManager.session(jen);
			BuilderManager.setFollow(player, !s.follow());
		} else {
			BuilderManager.say(player, "Sorry, I'm already building for someone else.");
		}
		event.setCancellationResult(InteractionResult.SUCCESS);
		event.setCanceled(true);
	}

	@SubscribeEvent
	public static void onChat(ServerChatEvent event) {
		String trigger = AIBuilderConfig.get().chatTrigger;
		ServerPlayer asker = event.getPlayer();
		if (net.mcreator.aibuilder.builder.talk.Clarify.pending(asker)) {
			// Jen asked a question: the next message is the answer, with or without the trigger word
			String raw = event.getRawText();
			asker.level().getServer().execute(() -> {
				if (!net.mcreator.aibuilder.builder.talk.Clarify.answer(asker, raw) && trigger != null && !trigger.isBlank()) {
					Matcher a = Pattern.compile("^\\s*" + Pattern.quote(trigger) + "\\b[\\s,:!]*(.*)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(raw);
					if (a.matches() && AIBuilderCommands.allowed(asker))
						handleChat(asker, a.group(1).trim());
				}
			});
			return;
		}
		if (trigger == null || trigger.isBlank())
			return;
		Matcher m = Pattern.compile("^\\s*" + Pattern.quote(trigger) + "\\b[\\s,:!]*(.*)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(event.getRawText());
		if (!m.matches())
			return;
		ServerPlayer player = event.getPlayer();
		if (!AIBuilderCommands.allowed(player))
			return;
		String text = m.group(1).trim();
		// run after the chat message itself has been broadcast
		player.level().getServer().execute(() -> handleChat(player, text));
	}

	private static void handleChat(ServerPlayer player, String text) {
		String lower = text.toLowerCase(Locale.ROOT);
		if (lower.isEmpty()) {
			BuilderManager.say(player, "Yes? Tell me what to build, e.g. \"" + AIBuilderConfig.get().chatTrigger + ", build a 2x2 piston door\".");
		} else if (lower.matches("(stop|cancel|abort)[.!]*")) {
			BuilderManager.cancel(player);
		} else if (lower.matches("(undo|remove it|tear it down)[.!]*")) {
			BuilderManager.undo(player);
		} else if (lower.matches("(stay|wait|stay here)[.!]*")) {
			BuilderManager.setFollow(player, false);
		} else if (lower.matches("(come|come here|come back)[.!]*")) {
			BuilderManager.callJen(player, () -> BuilderManager.setFollow(player, true));
		} else if (lower.matches("(follow|follow me)[.!]*")) {
			BuilderManager.setFollow(player, true);
		} else if (lower.matches("(status|what are you doing\\??)")) {
			BuilderManager.say(player, BuilderManager.status(player));
		} else if (lower.matches("(test|retest|test it)[.!]*")) {
			BuilderManager.retest(player);
		} else if (lower.matches("^(change|edit|modify|make it|add|remove|replace|move)\\b.*")) {
			BuilderManager.requestEdit(player, text);
		} else if (lower.matches("^(please\\s+)?(build|make|create|construct)\\b.*")) {
			BuilderManager.requestBuild(player, text); // the planner gets the player's own words
		} else {
			// anything else is conversation
			TalkManager.talk(player, text);
		}
	}

	@SubscribeEvent
	public static void onRegisterCommands(RegisterCommandsEvent event) {
		AIBuilderCommands.register(event.getDispatcher());
	}

	@SubscribeEvent
	public static void onServerStarted(ServerStartedEvent event) {
		AIBuilderConfig.reload();
		AIBuilderConfig.talkPrompt(); // writes the default talk prompt on first run
		net.mcreator.aibuilder.builder.library.BlueprintLibrary.reload();
		net.mcreator.aibuilder.builder.llm.ModelStatus.check(event.getServer());
	}

	/** Background check of the model server for the offline fallback. */
	@SubscribeEvent
	public static void onServerTick(net.neoforged.neoforge.event.tick.ServerTickEvent.Post event) {
		net.mcreator.aibuilder.builder.llm.ModelStatus.tick(event.getServer());
		net.mcreator.aibuilder.builder.library.LibraryWatcher.tick(event.getServer());
		net.mcreator.aibuilder.builder.talk.Clarify.tick(event.getServer());
	}

	@SubscribeEvent
	public static void onServerStopped(ServerStoppedEvent event) {
		BuilderManager.clearAll();
		TalkManager.clearAll();
		net.mcreator.aibuilder.builder.talk.Clarify.clearAll();
		net.mcreator.aibuilder.builder.bench.BenchmarkHarness.reset();
		net.mcreator.aibuilder.builder.library.LibraryWatcher.reset();
	}
}
