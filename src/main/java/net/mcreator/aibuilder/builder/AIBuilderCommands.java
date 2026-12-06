package net.mcreator.aibuilder.builder;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;

import com.mojang.brigadier.arguments.IntegerArgumentType;

import net.mcreator.aibuilder.builder.bench.BenchmarkHarness;
import net.mcreator.aibuilder.builder.library.BlueprintLibrary;
import net.mcreator.aibuilder.builder.library.BlueprintRecorder;
import net.mcreator.aibuilder.builder.plan.PlanValidator;

import java.util.List;
import java.util.function.Consumer;

/**
 * /aibuild &lt;description&gt;      design + build something in front of you
 * /aibuild edit &lt;change&gt;      change the last build ("add a second floor")
 * /aibuild talk &lt;message&gt;     talk to Jen (same LM Studio / OpenAI-compatible server)
 * /aibuild library ...         blueprint library: list, info, build, learn, record, describe
 * /aibuild memory [clear]       show or reset Jen's memory note of earlier conversation
 * /aibuild undo | cancel | retest | status | come | follow | stay
 * /aibuild reload               reload config/aibuilder/aibuilder.json + talk_prompt.md (ops only)
 */
public final class AIBuilderCommands {
	private AIBuilderCommands() {
	}

	public static boolean allowed(ServerPlayer player) {
		return !AIBuilderConfig.get().opOnly || Commands.LEVEL_GAMEMASTERS.check(player.permissions());
	}

	public static void register(CommandDispatcher<CommandSourceStack> d) {
		d.register(Commands.literal("aibuild").requires(src -> !AIBuilderConfig.get().opOnly || Commands.LEVEL_GAMEMASTERS.check(src.permissions()))
				.then(Commands.literal("edit").then(Commands.argument("change", StringArgumentType.greedyString())
						.executes(c -> player(c, p -> BuilderManager.requestEdit(p, StringArgumentType.getString(c, "change"))))))
				.then(Commands.literal("answer").then(Commands.argument("answer", StringArgumentType.greedyString())
						.executes(c -> player(c, p -> {
							if (!net.mcreator.aibuilder.builder.talk.Clarify.answer(p, StringArgumentType.getString(c, "answer")))
								BuilderManager.say(p, "I didn't ask you anything just now.");
						}))))
				.then(Commands.literal("talk").then(Commands.argument("message", StringArgumentType.greedyString())
						.executes(c -> player(c, p -> net.mcreator.aibuilder.builder.talk.TalkManager.talk(p, StringArgumentType.getString(c, "message"))))))
				.then(library())
				.then(bench())
				.then(train())
				.then(Commands.literal("generate").then(Commands.argument("request", StringArgumentType.greedyString())
						.executes(c -> player(c, p -> generate(p, StringArgumentType.getString(c, "request"))))))
				.then(Commands.literal("redstone").then(Commands.argument("logic", StringArgumentType.greedyString())
						.executes(c -> player(c, p -> redstone(p, StringArgumentType.getString(c, "logic"))))))
				.then(Commands.literal("undo").executes(c -> player(c, BuilderManager::undo)))
				.then(Commands.literal("cancel").executes(c -> player(c, BuilderManager::cancel)))
				.then(Commands.literal("retest").executes(c -> player(c, BuilderManager::retest)))
				.then(Commands.literal("come").executes(c -> player(c, p -> BuilderManager.callJen(p, () -> BuilderManager.setFollow(p, true)))))
				.then(Commands.literal("follow").executes(c -> player(c, p -> BuilderManager.setFollow(p, true))))
				.then(Commands.literal("stay").executes(c -> player(c, p -> BuilderManager.setFollow(p, false))))
				.then(Commands.literal("status").executes(c -> player(c, p -> BuilderManager.say(p, BuilderManager.status(p)))))
				.then(Commands.literal("memory").executes(c -> player(c, AIBuilderCommands::showMemory))
						.then(Commands.literal("clear").executes(c -> player(c, AIBuilderCommands::clearMemory))))
				.then(Commands.literal("reload").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS)).executes(c -> {
					AIBuilderConfig.reload();
					AIBuilderConfig.talkPrompt();
					net.mcreator.aibuilder.builder.llm.LlmClient.clearModelCache();
					net.mcreator.aibuilder.builder.llm.ModelStatus.check(c.getSource().getServer());
					BlueprintLibrary.reload();
					net.mcreator.aibuilder.builder.gen.VoxelGenerator.reset();
					AIBuilderConfig cfg = AIBuilderConfig.get();
					c.getSource().sendSuccess(() -> Component.literal("[AIBuilder] Reloaded. Model " + (cfg.model.isBlank() ? "(whatever is loaded)" : cfg.model) + " @ " + cfg.baseUrl), false);
					return 1;
				}))
				.then(Commands.argument("description", StringArgumentType.greedyString())
						.executes(c -> player(c, p -> BuilderManager.requestBuild(p, StringArgumentType.getString(c, "description")))))
				.executes(c -> {
					c.getSource().sendSuccess(() -> Component.literal("Usage: /aibuild <what to build>  |  /aibuild edit <change>  |  /aibuild talk <message>  |  /aibuild generate [WxHxD] <text>  |  /aibuild redstone <out> = <logic>  |  /aibuild library ...  |  /aibuild memory [clear]  |  /aibuild undo|cancel|retest|status|come|follow|stay|reload"),
							false);
					return 1;
				}));
	}

	/**
	 * /aibuild generate [WxHxD] [seed=N] &lt;description&gt; - build straight from the voxel generator (no plan model, works offline).
	 * Size is x (width) by y (height) by z (depth); default 9x8x9.
	 */
	private static void generate(net.minecraft.server.level.ServerPlayer p, String request) {
		var gen = net.mcreator.aibuilder.builder.gen.VoxelGenerator.get();
		if (gen == null) {
			BuilderManager.say(p, "I can't: " + net.mcreator.aibuilder.builder.gen.VoxelGenerator.loadError());
			return;
		}
		int[] size = {9, 8, 9};
		long seed = net.mcreator.aibuilder.builder.gen.GeneratedBuild.newSeed();
		java.util.List<String> words = new java.util.ArrayList<>(java.util.List.of(request.trim().split("\\s+")));
		while (!words.isEmpty()) {
			String w = words.get(0).toLowerCase(java.util.Locale.ROOT);
			java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)x(\\d+)x(\\d+)").matcher(w);
			if (m.matches()) {
				size = new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3))};
			} else if (w.matches("seed=\\d+")) {
				seed = Long.parseLong(w.substring(5));
			} else
				break;
			words.remove(0);
		}
		String text = String.join(" ", words);
		if (text.isBlank()) {
			BuilderManager.say(p, "Usage: /aibuild generate [WxHxD] [seed=N] <description>, e.g. /aibuild generate 11x9x9 small spruce cabin");
			return;
		}
		BuilderManager.buildGenerated(p, text, net.mcreator.aibuilder.builder.gen.GeneratedBuild.plan("generated build", text, java.util.List.of(),
				size[0], size[1], size[2], java.util.Map.of(), seed));
	}

	/**
	 * /aibuild redstone &lt;name&gt; = &lt;expression&gt;; ... - compile lever-to-lamp logic with the redstone compiler (no model) and
	 * build it with truth-table tests. Example: /aibuild redstone light = a and not b
	 */
	private static void redstone(net.minecraft.server.level.ServerPlayer p, String logic) {
		net.mcreator.aibuilder.builder.redstone.LogicCompiler.Result r;
		try {
			r = net.mcreator.aibuilder.builder.redstone.LogicCompiler.compile(net.mcreator.aibuilder.builder.redstone.LogicSpec.parseText(logic));
		} catch (IllegalArgumentException e) {
			BuilderManager.say(p, "I can't build that circuit: " + e.getMessage());
			return;
		}
		net.mcreator.aibuilder.AibuilderMod.LOGGER.info("[AIBuilder] redstone compiler: {} -> {} gates, {} repeaters, {}x{}; {}", logic, r.gates(), r.repeaters(), r.width(), r.length(), r.netlist());
		BuilderManager.buildComputed(p, "redstone logic: " + logic, r.planJson(),
				"Wiring \"" + logic.trim() + "\": " + r.gates() + " torch gates, " + r.repeaters() + " repeaters, " + r.width() + "x" + r.length() + " blocks.",
				new BuilderManager.Built("redstone", null, 0, logic.trim()), BuilderManager.Mode.NEW);
	}

	private static final SuggestionProvider<CommandSourceStack> NAMES = (c, b) -> SharedSuggestionProvider.suggest(BlueprintLibrary.names(), b);
	private static final SuggestionProvider<CommandSourceStack> ROTATIONS = (c, b) -> SharedSuggestionProvider.suggest(new String[]{"none", "right", "left", "180"}, b);

	/**
	 * /aibuild library list [filter]            - designs Jen knows (library folder + schematics folders)
	 * /aibuild library info &lt;name&gt;
	 * /aibuild library build &lt;name&gt; [none|right|left|180]
	 * /aibuild library learn &lt;name&gt; &lt;from&gt; &lt;to&gt; [description] - teach: capture a working contraption + record its behaviour
	 * /aibuild library record                    - record tests for the library design Jen just built (verifies imported schematics)
	 * /aibuild library describe &lt;name&gt; &lt;text&gt;  - description/keywords used to find it for prompts
	 * /aibuild library export                    - write training/library_dataset.jsonl for fine-tuning
	 */
	private static LiteralArgumentBuilder<CommandSourceStack> library() {
		return Commands.literal("library")
				.then(Commands.literal("list").executes(c -> list(c, "")).then(Commands.argument("filter", StringArgumentType.greedyString()).executes(c -> list(c, StringArgumentType.getString(c, "filter")))))
				.then(Commands.literal("info").then(Commands.argument("name", StringArgumentType.word()).suggests(NAMES).executes(AIBuilderCommands::info)))
				.then(Commands.literal("build").then(Commands.argument("name", StringArgumentType.word()).suggests(NAMES)
						.executes(c -> player(c, p -> BuilderManager.buildBlueprint(p, StringArgumentType.getString(c, "name"), null)))
						.then(Commands.argument("rotate", StringArgumentType.word()).suggests(ROTATIONS)
								.executes(c -> player(c, p -> BuilderManager.buildBlueprint(p, StringArgumentType.getString(c, "name"), StringArgumentType.getString(c, "rotate")))))))
				.then(Commands.literal("learn").then(Commands.argument("name", StringArgumentType.word())
						.then(Commands.argument("from", BlockPosArgument.blockPos()).then(Commands.argument("to", BlockPosArgument.blockPos())
								.executes(c -> learn(c, ""))
								.then(Commands.argument("description", StringArgumentType.greedyString()).executes(c -> learn(c, StringArgumentType.getString(c, "description"))))))))
				.then(Commands.literal("record").executes(c -> player(c, BuilderManager::recordLastBlueprint)))
				.then(Commands.literal("describe").then(Commands.argument("name", StringArgumentType.word()).suggests(NAMES)
						.then(Commands.argument("text", StringArgumentType.greedyString()).executes(AIBuilderCommands::describe))));
	}

	private static final SuggestionProvider<CommandSourceStack> EXPERIMENTS = (c, b) -> SharedSuggestionProvider.suggest(BenchmarkHarness.EXPERIMENTS.keySet(), b);
	private static final SuggestionProvider<CommandSourceStack> CONDITIONS = (c, b) -> {
		var exp = BenchmarkHarness.EXPERIMENTS.get(StringArgumentType.getString(c, "experiment"));
		return SharedSuggestionProvider.suggest(exp == null ? List.of() : exp.conditions().keySet(), b);
	};

	/**
	 * Research benchmark harness (ops only), see benchmark/README.md:
	 * /aibuild bench setstart                                  - the fixed start position for every build run
	 * /aibuild bench check                                     - what the harness finds (tasks, utterances, start, model)
	 * /aibuild bench run &lt;experiment&gt; &lt;condition&gt; [repeats] [model] - run (or resume) one condition
	 * /aibuild bench status | stop
	 */
	private static LiteralArgumentBuilder<CommandSourceStack> bench() {
		return Commands.literal("bench").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
				.then(Commands.literal("setstart").executes(c -> player(c, p -> BenchmarkHarness.setStart(p, msg -> bench(p, msg)))))
				.then(Commands.literal("check").executes(c -> player(c, p -> BenchmarkHarness.check(msg -> bench(p, msg)))))
				.then(Commands.literal("status").executes(c -> player(c, p -> BenchmarkHarness.status(msg -> bench(p, msg)))))
				.then(Commands.literal("stop").executes(c -> player(c, p -> BenchmarkHarness.stop(msg -> bench(p, msg)))))
				.then(Commands.literal("run").then(Commands.argument("experiment", StringArgumentType.word()).suggests(EXPERIMENTS)
						.then(Commands.argument("condition", StringArgumentType.word()).suggests(CONDITIONS)
								.executes(c -> benchRun(c, 3, null))
								.then(Commands.argument("repeats", IntegerArgumentType.integer(1, 10))
										.executes(c -> benchRun(c, IntegerArgumentType.getInteger(c, "repeats"), null))
										.then(Commands.argument("model", StringArgumentType.greedyString())
												.executes(c -> benchRun(c, IntegerArgumentType.getInteger(c, "repeats"), StringArgumentType.getString(c, "model"))))))));
	}

	/** Training-data export (ops only): /aibuild train voxels - library designs and verified builds as voxel samples. */
	private static LiteralArgumentBuilder<CommandSourceStack> train() {
		return Commands.literal("train").requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
				.then(Commands.literal("voxels").executes(c -> {
					CommandSourceStack src = c.getSource();
					var server = src.getServer();
					java.util.function.Consumer<String> say = msg -> server.execute(() -> src.sendSuccess(() -> Component.literal("[AIBuilder] " + msg).withStyle(ChatFormatting.AQUA), false));
					if (!net.mcreator.aibuilder.builder.train.VoxelExporter.exportAllAsync(say))
						say.accept("A voxel export is already running.");
					return 1;
				}).then(Commands.literal("check").executes(c -> {
					CommandSourceStack src = c.getSource();
					net.mcreator.aibuilder.builder.train.VoxelCheck.run(msg -> src.sendSuccess(() -> Component.literal("[AIBuilder] " + msg).withStyle(ChatFormatting.AQUA), false));
					return 1;
				})));
	}

	private static int benchRun(CommandContext<CommandSourceStack> c, int repeats, String model) throws CommandSyntaxException {
		return player(c, p -> BenchmarkHarness.start(p, StringArgumentType.getString(c, "experiment"), StringArgumentType.getString(c, "condition"), repeats, model, msg -> bench(p, msg)));
	}

	private static void bench(ServerPlayer p, String msg) {
		p.sendSystemMessage(Component.literal("[Bench] " + msg).withStyle(ChatFormatting.AQUA));
	}

	private static int list(CommandContext<CommandSourceStack> c, String filter) {
		var all = filter.isBlank() ? List.copyOf(BlueprintLibrary.all()) : BlueprintLibrary.search(filter, 50);
		if (all.isEmpty()) {
			c.getSource().sendSuccess(() -> Component.literal("[AIBuilder] No designs" + (filter.isBlank() ? " yet. Put .litematic/.schem/.schematic/.nbt files in " + BlueprintLibrary.dir()
					+ " (or your schematics folder) and /aibuild reload, or teach one with /aibuild library learn." : " match \"" + filter + "\".")), false);
			return 1;
		}
		c.getSource().sendSuccess(() -> Component.literal("[AIBuilder] " + all.size() + " design(s):").withStyle(ChatFormatting.GOLD), false);
		for (BlueprintLibrary.Entry e : all)
			c.getSource().sendSuccess(() -> Component.literal(" - ").append(Component.literal(e.name).withStyle(e.verified ? ChatFormatting.GREEN : ChatFormatting.WHITE))
					.append(Component.literal((e.verified ? " [verified] " : " ") + (e.description.isBlank() ? "" : e.description)).withStyle(ChatFormatting.GRAY)), false);
		return 1;
	}

	private static int info(CommandContext<CommandSourceStack> c) {
		String name = StringArgumentType.getString(c, "name");
		BlueprintLibrary.Entry e = BlueprintLibrary.get(name);
		if (e == null) {
			c.getSource().sendFailure(Component.literal("[AIBuilder] Unknown design " + name));
			return 0;
		}
		String size;
		try {
			var p = e.plan();
			size = p.sizeX() + "x" + p.sizeY() + "x" + p.sizeZ() + ", " + p.blocks.values().stream().filter(st -> !st.isAir()).count() + " blocks";
		} catch (Exception ex) {
			size = "unreadable: " + ex.getMessage();
		}
		String text = e.name + (e.verified ? " [verified]" : "") + "\n  " + size + "\n  inputs: " + e.inputs().stream().map(PlanValidator::str).toList() + ", tests: " + e.tests.size()
				+ "\n  source: " + e.source + (e.author.isBlank() ? "" : " by " + e.author) + " (" + e.file.getFileName() + ")" + "\n  " + (e.description.isBlank() ? "no description - add one with /aibuild library describe" : e.description)
				+ (e.warnings.isEmpty() ? "" : "\n  notes: " + String.join("; ", e.warnings));
		c.getSource().sendSuccess(() -> Component.literal(text), false);
		return 1;
	}

	private static int learn(CommandContext<CommandSourceStack> c, String description) throws CommandSyntaxException {
		ServerPlayer p = c.getSource().getPlayerOrException();
		String name = StringArgumentType.getString(c, "name");
		BlockPos from = BlockPosArgument.getLoadedBlockPos(c, "from"), to = BlockPosArgument.getLoadedBlockPos(c, "to");
		BlueprintRecorder.learn(p, name, from, to, description, msg -> BuilderManager.say(p, msg));
		return 1;
	}

	private static int describe(CommandContext<CommandSourceStack> c) {
		BlueprintLibrary.Entry e = BlueprintLibrary.get(StringArgumentType.getString(c, "name"));
		if (e == null) {
			c.getSource().sendFailure(Component.literal("[AIBuilder] Unknown design"));
			return 0;
		}
		e.description = StringArgumentType.getString(c, "text");
		try {
			BlueprintLibrary.saveMeta(e);
			c.getSource().sendSuccess(() -> Component.literal("[AIBuilder] Saved description of " + e.name), false);
		} catch (Exception ex) {
			c.getSource().sendFailure(Component.literal("[AIBuilder] Could not save: " + ex.getMessage()));
		}
		return 1;
	}

	private static void showMemory(ServerPlayer p) {
		net.mcreator.aibuilder.entity.JenEntity jen = BuilderManager.findOwnedJen(p);
		if (jen == null) {
			BuilderManager.say(p, "I'm not working for you right now, so there's no memory to show.");
			return;
		}
		String note = net.mcreator.aibuilder.builder.talk.TalkMemory.note(jen);
		int ctx = net.mcreator.aibuilder.builder.llm.ContextWindow.tokens();
		p.sendSystemMessage(Component.literal("[Jen's memory] " + (note.isBlank() ? "(empty: nothing has been summarized yet)" : note)).withStyle(net.minecraft.ChatFormatting.GRAY));
		p.sendSystemMessage(Component.literal("Context: " + ctx + " tokens" + (net.mcreator.aibuilder.builder.llm.ContextWindow.reported() ? " (reported by the server)" : " (config contextTokens)")
				+ ", compact at " + Math.round(AIBuilderConfig.get().compactAt * 100) + "%, keep " + AIBuilderConfig.get().talkKeepTurns + " turns.").withStyle(net.minecraft.ChatFormatting.GRAY));
	}

	private static void clearMemory(ServerPlayer p) {
		net.mcreator.aibuilder.entity.JenEntity jen = BuilderManager.findOwnedJen(p);
		if (jen == null) {
			BuilderManager.say(p, "I'm not working for you right now.");
			return;
		}
		net.mcreator.aibuilder.builder.talk.TalkMemory.clear(jen);
		net.mcreator.aibuilder.builder.talk.TalkManager.clearHistory(jen.getUUID());
		BuilderManager.say(p, "Done, I've forgotten our earlier conversations.");
	}

	private static int player(CommandContext<CommandSourceStack> c, Consumer<ServerPlayer> action) throws CommandSyntaxException {
		action.accept(c.getSource().getPlayerOrException());
		return 1;
	}
}
