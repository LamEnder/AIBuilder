package net.mcreator.aibuilder.builder.train;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Round-trip check of the voxel export (/aibuild train voxels check). For every sample in training/voxels/*.jsonl:
 * unpack all four channels, parse the lossless block states back into BlockStates, recompute shape, orientation and
 * slot from them with the exporter's own rules and compare with the stored channels. Also checks that the 8
 * augmentations of one build have the same block count per slot. Reads files only.
 */
public final class VoxelCheck {
	private VoxelCheck() {
	}

	/** Inverse of {@link VoxelExporter#packed}. */
	public static int[] unpack(JsonObject packed, int n) {
		int bits = packed.get("bits").getAsInt();
		JsonArray a = packed.getAsJsonArray("data");
		long[] data = new long[a.size()];
		for (int i = 0; i < data.length; i++)
			data[i] = a.get(i).getAsLong();
		long mask = (1L << bits) - 1;
		int[] out = new int[n];
		for (int i = 0; i < n; i++) {
			long start = (long) i * bits;
			int idx = (int) (start >> 6), off = (int) (start & 63);
			long v = data[idx] >>> off;
			if (off + bits > 64)
				v |= data[idx + 1] << (64 - off);
			out[i] = (int) (v & mask);
		}
		return out;
	}

	public static void run(Consumer<String> say) {
		Path dir = VoxelExporter.dir();
		List<String> orientations = new ArrayList<>();
		try {
			JsonObject v = JsonParser.parseString(Files.readString(dir.resolve("vocab.json"), StandardCharsets.UTF_8)).getAsJsonObject();
			v.getAsJsonArray("orientations").forEach(e -> orientations.add(e.getAsString()));
		} catch (IOException | RuntimeException e) {
			say.accept("No readable vocab.json in " + dir + ". Run /aibuild train voxels first.");
			return;
		}
		List<Path> files;
		try (Stream<Path> s = Files.list(dir)) {
			files = s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).sorted().toList();
		} catch (IOException e) {
			say.accept("Cannot read " + dir + ": " + e.getMessage());
			return;
		}
		int samples = 0, bad = 0, groupsBad = 0;
		List<String> problems = new ArrayList<>();
		for (Path f : files) {
			Map<String, Map<Integer, Integer>> groupCounts = new HashMap<>();
			int lineNo = 0;
			try {
				for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
					lineNo++;
					if (line.isBlank())
						continue;
					samples++;
					String where = f.getFileName() + ":" + lineNo;
					try {
						String err = checkSample(JsonParser.parseString(line).getAsJsonObject(), orientations, groupCounts);
						if (err != null) {
							bad++;
							problems.add(where + " " + err);
						}
					} catch (RuntimeException e) {
						bad++;
						problems.add(where + " unreadable: " + e);
					}
				}
			} catch (IOException e) {
				problems.add(f.getFileName() + ": " + e.getMessage());
			}
			Map<String, Map<Integer, Integer>> first = new HashMap<>();
			for (var g : groupCounts.entrySet()) {
				String group = g.getKey().substring(0, g.getKey().lastIndexOf('#'));
				Map<Integer, Integer> prev = first.putIfAbsent(group, g.getValue());
				if (prev != null && !prev.equals(g.getValue())) {
					groupsBad++;
					problems.add(f.getFileName() + " group " + group + ": slot counts differ between augmentations");
				}
			}
		}
		say.accept("Voxel round-trip: " + (samples - bad) + "/" + samples + " samples OK in " + files.size() + " file(s)"
				+ (groupsBad > 0 ? ", " + groupsBad + " group mismatch(es)" : "") + ".");
		problems.stream().limit(8).forEach(p -> say.accept("  " + p));
		if (problems.size() > 8)
			say.accept("  ... and " + (problems.size() - 8) + " more (see latest.log)");
		problems.forEach(p -> net.mcreator.aibuilder.AibuilderMod.LOGGER.warn("[AIBuilder] voxel check: {}", p));
	}

	/** Returns null if the sample is consistent, else the first problem found. */
	private static String checkSample(JsonObject o, List<String> orientations, Map<String, Map<Integer, Integer>> groupCounts) {
		JsonArray size = o.getAsJsonArray("size");
		int sx = size.get(0).getAsInt(), sy = size.get(1).getAsInt(), sz = size.get(2).getAsInt(), n = sx * sy * sz;
		int[] shape = unpack(o.getAsJsonObject("shape"), n), orient = unpack(o.getAsJsonObject("orient"), n), slot = unpack(o.getAsJsonObject("slot"), n);
		JsonObject st = o.getAsJsonObject("states");
		int[] state = unpack(st, n);
		List<BlockState> states = new ArrayList<>();
		for (JsonElement e : st.getAsJsonArray("palette")) {
			try {
				states.add(BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, e.getAsString(), false).blockState());
			} catch (Exception ex) {
				return "state " + e.getAsString() + " does not parse: " + ex.getMessage();
			}
		}
		Map<String, Integer> slotOf = new HashMap<>();
		for (JsonElement e : o.getAsJsonArray("palette"))
			slotOf.put(e.getAsJsonObject().get("block").getAsString(), e.getAsJsonObject().get("slot").getAsInt());
		VoxelExporter.Shape[] shapes = VoxelExporter.Shape.values();
		Map<Integer, Integer> counts = new TreeMap<>();
		Set<String> ignored = new HashSet<>();
		for (int i = 0; i < n; i++) {
			if (state[i] >= states.size())
				return "state index out of range at " + i;
			BlockState s = states.get(state[i]);
			VoxelExporter.Shape sh = VoxelExporter.shapeOf(s);
			if (shape[i] >= shapes.length || shapes[shape[i]] != sh)
				return "shape at " + i + ": stored " + shape[i] + ", block " + s + " is " + sh;
			if (orient[i] >= orientations.size() || !orientations.get(orient[i]).equals(VoxelExporter.orientationOf(s)))
				return "orientation at " + i + " does not match " + s;
			int expected = s.isAir() ? 0 : slotOf.getOrDefault(VoxelExporter.materialOf(s, sh, ignored), -1);
			if (slot[i] != expected)
				return "slot at " + i + ": stored " + slot[i] + ", expected " + expected + " for " + s;
			if (!s.isAir())
				counts.merge(slot[i], 1, Integer::sum);
		}
		if (states.isEmpty() || states.get(0).getBlock() != Blocks.AIR)
			return "states palette must start with air";
		groupCounts.put(o.get("id").getAsString(), counts);
		return null;
	}
}
