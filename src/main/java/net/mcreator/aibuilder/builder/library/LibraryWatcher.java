package net.mcreator.aibuilder.builder.library;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.plan.BuildPlan;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Drop-in import: watches config/aibuilder/library/ and picks up new, changed or deleted designs without
 * /aibuild reload. A new design without a .meta.json gets one written automatically (description, search tags
 * and a default rotation so its door faces the player); an existing .meta.json is never overwritten, so edits stay.
 * Operators are told in chat what was imported.
 */
public final class LibraryWatcher {
	private static final int INTERVAL_TICKS = 100;

	/** Feature words found in a design: block id fragment -> (description phrase, search tags). */
	private record Feature(String match, String phrase, List<String> tags) {
	}

	private static final List<Feature> FEATURES = List.of(
			new Feature("_bed", "beds", List.of("house", "home", "bedroom")),
			// no phrase: "door" in the description would match redstone door requests
			new Feature("_door", "", List.of("house", "building")),
			new Feature("crafting_table", "a crafting table", List.of("workshop")),
			new Feature("furnace", "a furnace", List.of("workshop", "kitchen")),
			new Feature("smoker", "a smoker", List.of("kitchen")),
			new Feature("anvil", "an anvil", List.of("blacksmith", "forge")),
			new Feature("chest", "chests", List.of("storage")),
			new Feature("barrel", "barrels", List.of("storage")),
			new Feature("bookshelf", "bookshelves", List.of("library")),
			new Feature("enchanting_table", "an enchanting table", List.of("enchanting")),
			new Feature("brewing_stand", "a brewing stand", List.of("brewing")),
			new Feature("water", "water", List.of("pool", "fountain")),
			new Feature("farmland", "farmland", List.of("farm")),
			new Feature("redstone_wire", "redstone", List.of("redstone", "mechanism")),
			new Feature("piston", "pistons", List.of("redstone", "mechanism")),
			new Feature("rail", "rails", List.of("railway")),
			new Feature("lantern", "lanterns", List.of()),
			new Feature("glass", "windows", List.of()),
			new Feature("fence", "fences", List.of()));

	private static int ticks;
	/** Signature of the folder at the last check, and the one last processed. */
	private static @Nullable Map<String, String> seen, processed;

	private LibraryWatcher() {
	}

	/** Called when the server stops, so the next start takes a fresh look. */
	public static void reset() {
		seen = null;
		processed = null;
		ticks = 0;
	}

	/** Called every server tick. */
	public static void tick(MinecraftServer server) {
		if (++ticks < INTERVAL_TICKS)
			return;
		ticks = 0;
		Map<String, String> now = signature();
		if (processed == null) {
			// first check after start: the library was just loaded; describe designs dropped in while the game was closed
			processed = now;
			seen = now;
			describeMissing(server, Set.of(), false);
			return;
		}
		boolean stable = now.equals(seen); // unchanged for one interval, so no file is still being copied
		seen = now;
		if (!stable || now.equals(processed))
			return;
		Set<String> before = processed.keySet();
		processed = now;
		Set<String> old = new LinkedHashSet<>(BlueprintLibrary.names());
		BlueprintLibrary.reload();
		Set<String> removed = new LinkedHashSet<>(old);
		removed.removeAll(BlueprintLibrary.names());
		for (String r : removed)
			notify(server, "Design removed from the library: " + r, ChatFormatting.GRAY);
		describeMissing(server, before, true);
	}

	/** File name -> size:mtime of every design file in the library folder. */
	private static Map<String, String> signature() {
		Map<String, String> sig = new TreeMap<>();
		Path d = BlueprintLibrary.dir();
		if (!Files.isDirectory(d))
			return sig;
		try (Stream<Path> files = Files.walk(d, 3)) {
			files.filter(Files::isRegularFile).forEach(f -> {
				String fn = f.getFileName().toString().toLowerCase(Locale.ROOT);
				if (fn.endsWith(".meta.json") || !(SchematicReader.isSupported(f) || fn.endsWith(".json")))
					return;
				try {
					sig.put(d.relativize(f).toString(), Files.size(f) + ":" + Files.getLastModifiedTime(f).toMillis());
				} catch (IOException ignored) {
				}
			});
		} catch (IOException e) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Could not watch {}", d, e);
		}
		return sig;
	}

	/** Writes a .meta.json for every design in the library folder that has none. */
	private static void describeMissing(MinecraftServer server, Set<String> knownFiles, boolean announce) {
		for (BlueprintLibrary.Entry e : new ArrayList<>(BlueprintLibrary.all())) {
			if (e.readOnly || Files.exists(BlueprintLibrary.dir().resolve(e.name + ".meta.json")))
				continue;
			try {
				String summary = describe(e);
				BlueprintLibrary.saveMeta(e);
				AibuilderMod.LOGGER.info("[AIBuilder] Imported design {}: {}", e.name, summary);
				if (announce)
					notify(server, "Imported design \"" + e.name + "\": " + summary + " Edit " + e.name + ".meta.json to change its description or tags.", ChatFormatting.GREEN);
			} catch (IOException ex) {
				AibuilderMod.LOGGER.warn("[AIBuilder] Could not import {}: {}", e.name, ex.getMessage());
				if (announce)
					notify(server, "Could not import \"" + e.name + "\": " + ex.getMessage(), ChatFormatting.RED);
			}
		}
	}

	/** Fills in description, tags and rotation from the design itself. Returns a short summary for chat. */
	static String describe(BlueprintLibrary.Entry e) throws IOException {
		BuildPlan plan = e.plan();
		Map<String, Integer> counts = new HashMap<>();
		for (BlockState s : plan.blocks.values())
			if (!s.isAir())
				counts.merge(BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath(), 1, Integer::sum);
		int total = counts.values().stream().mapToInt(Integer::intValue).sum();
		String materials = counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(4).map(x -> x.getKey().replace('_', ' '))
				.collect(Collectors.joining(", "));

		Set<String> phrases = new LinkedHashSet<>();
		Set<String> tags = new LinkedHashSet<>(BlueprintLibrary.keywords(e.name.replace('_', ' ').replace('-', ' ')));
		for (Feature f : FEATURES)
			if (counts.keySet().stream().anyMatch(id -> id.contains(f.match()) && !(f.match().equals("_door") && id.contains("trapdoor")))) {
				if (!f.phrase().isEmpty())
					phrases.add(f.phrase());
				tags.addAll(f.tags());
			}

		String front = frontSide(plan);
		e.rotate = switch (front) {
			case "east" -> "right";
			case "north" -> "180";
			case "west" -> "left";
			default -> "none";
		};
		String size = plan.sizeX() + "x" + plan.sizeY() + "x" + plan.sizeZ();
		if (e.description.isBlank())
			e.description = "Imported design " + e.name.replace('_', ' ') + ": " + size + ", " + total + " blocks, mostly " + materials
					+ (phrases.isEmpty() ? "." : ". Contains " + String.join(", ", phrases) + ".");
		if (e.tags.isEmpty())
			e.tags = tags.stream().filter(t -> t.length() > 1 && !t.chars().allMatch(Character::isDigit)).limit(12).toList();
		if (e.source.isBlank() || e.source.equals("imported"))
			e.source = "imported (auto-described)";

		StringBuilder sb = new StringBuilder(size + ", " + total + " blocks, mostly " + materials + ".");
		sb.append(front.isEmpty() ? " No door found, so it is built as stored." : " Front (door) on the " + front + " side, so it is turned to face you.");
		if (!e.warnings.isEmpty())
			sb.append(" Notes: ").append(String.join("; ", e.warnings)).append('.');
		return sb.toString();
	}

	/** The side of the design its door is on ("north", "south", "east", "west"), or "" without doors. */
	static String frontSide(BuildPlan plan) {
		Map<String, Integer> votes = new LinkedHashMap<>();
		for (Map.Entry<BlockPos, BlockState> b : plan.blocks.entrySet()) {
			BlockState s = b.getValue();
			if (!(s.getBlock() instanceof DoorBlock) || !s.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
					|| s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) != DoubleBlockHalf.LOWER)
				continue;
			BlockPos p = b.getKey();
			// nearest outside face of the bounding box
			int west = p.getX() - plan.min.getX(), east = plan.max.getX() - p.getX();
			int north = p.getZ() - plan.min.getZ(), south = plan.max.getZ() - p.getZ();
			int min = Math.min(Math.min(west, east), Math.min(north, south));
			String side = min == south ? "south" : min == east ? "east" : min == north ? "north" : "west";
			votes.merge(side, 1, Integer::sum);
		}
		return votes.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("");
	}

	private static void notify(MinecraftServer server, String msg, ChatFormatting color) {
		AibuilderMod.LOGGER.info("[AIBuilder] {}", msg);
		for (ServerPlayer p : server.getPlayerList().getPlayers())
			if (Commands.LEVEL_GAMEMASTERS.check(p.permissions()))
				p.sendSystemMessage(Component.literal("[AIBuilder] " + msg).withStyle(color));
	}
}
