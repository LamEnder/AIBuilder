package net.mcreator.aibuilder.builder.plan;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.mojang.brigadier.exceptions.CommandSyntaxException;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import net.mcreator.aibuilder.builder.AIBuilderConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Turns the model's JSON into a {@link BuildPlan}. Collects all problems so the model can fix them in one go. */
public final class PlanParser {
	private final List<String> errors = new ArrayList<>();
	private final Map<String, BlockState> palette = new HashMap<>();
	private final Map<String, BlockState> parseCache = new HashMap<>();
	private final LinkedHashMap<BlockPos, BlockState> blocks = new LinkedHashMap<>();
	private long volume = 0;
	/** Tests that come with placed library modules. */
	private final List<BuildPlan.Test> moduleTests = new ArrayList<>();
	private static final ThreadLocal<Integer> MODULE_DEPTH = ThreadLocal.withInitial(() -> 0);

	private PlanParser() {
	}

	public static BuildPlan parse(String json) throws PlanException {
		return new PlanParser().run(json);
	}

	private BuildPlan run(String json) throws PlanException {
		JsonObject root;
		try {
			root = JsonParser.parseString(json).getAsJsonObject();
		} catch (Exception e) {
			throw new PlanException(List.of("The answer is not valid JSON: " + e.getMessage()));
		}
		AIBuilderConfig cfg = AIBuilderConfig.get();
		String name = str(root, "name", "structure");
		String design = str(root, "design", "");

		if (root.has("palette") && root.get("palette").isJsonObject()) {
			for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("palette").entrySet()) {
				BlockState s = parseBlockString(e.getValue().getAsString(), "palette key '" + e.getKey() + "'");
				if (s != null)
					palette.put(e.getKey(), s);
			}
		}

		JsonArray ops = root.has("ops") && root.get("ops").isJsonArray() ? root.getAsJsonArray("ops") : new JsonArray();
		if (ops.isEmpty())
			errors.add("The plan has no \"ops\".");
		for (int i = 0; i < ops.size(); i++) {
			if (volume > cfg.maxBlocks)
				break;
			try {
				applyOp(ops.get(i).getAsJsonObject(), i);
			} catch (Exception e) {
				errors.add("ops[" + i + "]: " + e.getMessage());
			}
		}
		if (volume > cfg.maxBlocks)
			errors.add("The plan is too big (" + volume + " block placements, limit " + cfg.maxBlocks + "). Make it smaller.");

		expandMultiBlocks();

		List<BuildPlan.Test> tests = new ArrayList<>();
		if (root.has("tests") && root.get("tests").isJsonArray()) {
			JsonArray arr = root.getAsJsonArray("tests");
			for (int i = 0; i < arr.size(); i++) {
				try {
					tests.add(parseTest(arr.get(i).getAsJsonObject()));
				} catch (Exception e) {
					errors.add("tests[" + i + "]: " + e.getMessage());
				}
			}
		}

		tests.addAll(moduleTests);
		BuildPlan plan = new BuildPlan(name, design, blocks, tests, json);
		if (plan.sizeX() > cfg.maxSize || plan.sizeY() > cfg.maxSize || plan.sizeZ() > cfg.maxSize)
			errors.add("The structure is " + plan.sizeX() + "x" + plan.sizeY() + "x" + plan.sizeZ() + " but the limit is " + cfg.maxSize + " per axis.");
		if (!errors.isEmpty())
			throw new PlanException(errors);
		return plan;
	}

	// ------------------------------------------------------------------ ops

	private void applyOp(JsonObject op, int index) {
		String type = str(op, "op", "");
		switch (type) {
			case "fill", "hollow", "walls" -> {
				BlockPos a = pos(op, "from"), b = pos(op, "to");
				BlockState s = block(op, "block");
				int x0 = Math.min(a.getX(), b.getX()), x1 = Math.max(a.getX(), b.getX());
				int y0 = Math.min(a.getY(), b.getY()), y1 = Math.max(a.getY(), b.getY());
				int z0 = Math.min(a.getZ(), b.getZ()), z1 = Math.max(a.getZ(), b.getZ());
				long vol = (long) (x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1);
				if (volume + vol > AIBuilderConfig.get().maxBlocks) {
					volume += vol;
					return;
				}
				for (int x = x0; x <= x1; x++)
					for (int y = y0; y <= y1; y++)
						for (int z = z0; z <= z1; z++) {
							boolean side = x == x0 || x == x1 || z == z0 || z == z1;
							boolean shell = side || y == y0 || y == y1;
							if (type.equals("fill") || (type.equals("hollow") && shell) || (type.equals("walls") && side))
								put(new BlockPos(x, y, z), s);
							else if (type.equals("hollow"))
								put(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
						}
			}
			case "set" -> put(pos(op, "pos"), block(op, "block"));
			case "blocks" -> {
				BlockState s = block(op, "block");
				JsonArray arr = op.getAsJsonArray("positions");
				if (arr == null)
					throw new IllegalArgumentException("\"blocks\" needs a \"positions\" array");
				for (JsonElement e : arr)
					put(toPos(e.getAsJsonArray()), s);
			}
			case "layers" -> {
				BlockPos origin = op.has("origin") ? pos(op, "origin") : BlockPos.ZERO;
				JsonArray layers = op.getAsJsonArray("layers");
				if (layers == null)
					throw new IllegalArgumentException("\"layers\" op needs a \"layers\" array");
				for (int y = 0; y < layers.size(); y++) {
					JsonArray rows = layers.get(y).getAsJsonArray();
					for (int z = 0; z < rows.size(); z++) {
						String row = rows.get(z).getAsString();
						for (int x = 0; x < row.length(); x++) {
							char c = row.charAt(x);
							if (c == '.' || c == ' ')
								continue;
							String key = String.valueOf(c);
							BlockState s = palette.get(key);
							if (s == null) {
								if (c == '_')
									s = Blocks.AIR.defaultBlockState();
								else
									throw new IllegalArgumentException("character '" + c + "' (layer " + y + ", row " + z + ") is not a palette key");
							}
							put(origin.offset(x, y, z), s);
						}
					}
				}
			}
			case "module" -> placeModule(op);
			case "generate" -> placeGenerated(op);
			case "compose" -> {
				for (Map.Entry<BlockPos, BlockState> e : net.mcreator.aibuilder.builder.gen.ComposedBuild.place(op).entrySet())
					put(e.getKey(), e.getValue());
			}
			default -> throw new IllegalArgumentException("unknown op \"" + type + "\" (use fill, hollow, walls, set, blocks, layers, module"
					+ (net.mcreator.aibuilder.builder.gen.VoxelGenerator.available() ? ", generate)" : ")"));
		}
	}

	private void put(BlockPos p, BlockState s) {
		volume++;
		blocks.remove(p); // keep insertion order = last write
		blocks.put(p.immutable(), s);
	}

	/** {"op":"module","name":"t_flip_flop","origin":[x,y,z],"rotate":"clockwise_90"} - places a library design verbatim. */
	private void placeModule(JsonObject op) {
		String name = str(op, "name", "");
		net.mcreator.aibuilder.builder.library.BlueprintLibrary.Entry entry = net.mcreator.aibuilder.builder.library.BlueprintLibrary.get(name);
		if (entry == null)
			throw new IllegalArgumentException("there is no library module named \"" + name + "\"");
		if (MODULE_DEPTH.get() > 3)
			throw new IllegalArgumentException("modules are nested too deeply");
		BuildPlan module;
		MODULE_DEPTH.set(MODULE_DEPTH.get() + 1);
		try {
			module = entry.plan();
		} catch (java.io.IOException e) {
			throw new IllegalArgumentException(e.getMessage());
		} finally {
			MODULE_DEPTH.set(MODULE_DEPTH.get() - 1);
		}
		BlockPos origin = op.has("origin") ? pos(op, "origin") : BlockPos.ZERO;
		net.minecraft.world.level.block.Rotation rot = rotation(str(op, "rotate", "none"));
		// rotate around the module's own frame, then put its minimum corner at origin
		BlockPos a = module.min.rotate(rot), b = module.max.rotate(rot);
		BlockPos rmin = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
		java.util.function.Function<BlockPos, BlockPos> move = p -> p.rotate(rot).subtract(rmin).offset(origin);
		for (Map.Entry<BlockPos, BlockState> e : module.blocks.entrySet())
			put(move.apply(e.getKey()), e.getValue().rotate(rot));
		for (BuildPlan.Test t : module.tests) {
			List<BuildPlan.Expectation> ex = new ArrayList<>();
			for (BuildPlan.Expectation e : t.expect())
				ex.add(new BuildPlan.Expectation(move.apply(e.pos()), e.property(), e.equals(), e.block(), e.powered()));
			moduleTests.add(new BuildPlan.Test(name + ": " + t.name(), t.actionType(), t.actionPos() == null ? null : move.apply(t.actionPos()), t.waitTicks(), ex));
		}
	}

	/**
	 * {"op":"generate","prompt":"cozy oak cabin","size":[x,y,z],"origin":[x,y,z],"style":{"wall":"oak_planks",...},"tags":[...],"seed":n}
	 * - asks the voxel generator for a build and places it with its minimum corner at origin (door side facing south).
	 */
	private void placeGenerated(JsonObject op) {
		net.mcreator.aibuilder.builder.gen.VoxelGenerator gen = net.mcreator.aibuilder.builder.gen.VoxelGenerator.get();
		if (gen == null)
			throw new IllegalArgumentException(net.mcreator.aibuilder.builder.gen.VoxelGenerator.loadError());
		net.mcreator.aibuilder.builder.gen.VoxelGenerator.Request req = net.mcreator.aibuilder.builder.gen.VoxelGenerator.request(op);
		Map<String, String> style = new HashMap<>();
		if (op.has("style") && op.get("style").isJsonObject())
			for (Map.Entry<String, JsonElement> e : op.getAsJsonObject("style").entrySet())
				if (e.getValue().isJsonPrimitive())
					style.put(e.getKey(), e.getValue().getAsString());
		net.mcreator.aibuilder.builder.gen.VoxelGenerator.Grid grid;
		try {
			grid = gen.generate(req);
		} catch (ai.onnxruntime.OrtException e) {
			throw new IllegalArgumentException("the voxel generator failed: " + e.getMessage());
		}
		boolean water = net.mcreator.aibuilder.builder.gen.VoxelDecoder.wantsWater(op, req);
		net.mcreator.aibuilder.builder.gen.VoxelDecoder.Result r = net.mcreator.aibuilder.builder.gen.VoxelDecoder.decode(gen, grid, req.sx(), req.sy(), req.sz(), style,
				water, water && net.mcreator.aibuilder.builder.gen.VoxelDecoder.isFountain(req));
		if (r.blocks().isEmpty())
			throw new IllegalArgumentException("the voxel generator returned an empty build for \"" + req.prompt() + "\"; try another prompt or seed");
		BlockPos origin = op.has("origin") ? pos(op, "origin") : BlockPos.ZERO;
		for (Map.Entry<BlockPos, BlockState> e : r.blocks().entrySet())
			put(e.getKey().offset(origin), e.getValue());
	}

	static net.minecraft.world.level.block.Rotation rotation(String r) {
		return switch (r.toLowerCase(java.util.Locale.ROOT).replace(" ", "_")) {
			case "clockwise_90", "cw90", "cw", "90", "right", "west" -> net.minecraft.world.level.block.Rotation.CLOCKWISE_90;
			case "180", "clockwise_180", "half", "north" -> net.minecraft.world.level.block.Rotation.CLOCKWISE_180;
			case "counterclockwise_90", "ccw90", "ccw", "270", "-90", "left", "east" -> net.minecraft.world.level.block.Rotation.COUNTERCLOCKWISE_90;
			default -> net.minecraft.world.level.block.Rotation.NONE;
		};
	}

	/** Adds the missing halves of doors, tall plants and beds. */
	private void expandMultiBlocks() {
		Map<BlockPos, BlockState> extra = new LinkedHashMap<>();
		for (Map.Entry<BlockPos, BlockState> e : blocks.entrySet()) {
			BlockState s = e.getValue();
			BlockPos p = e.getKey();
			if (s.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER) {
				BlockPos up = p.above();
				BlockState there = blocks.get(up);
				if (there == null || !there.is(s.getBlock()))
					extra.put(up, s.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
			}
			if (s.hasProperty(BlockStateProperties.BED_PART) && s.hasProperty(BlockStateProperties.HORIZONTAL_FACING) && s.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT) {
				Direction f = s.getValue(BlockStateProperties.HORIZONTAL_FACING);
				BlockPos head = p.relative(f);
				BlockState there = blocks.get(head);
				if (there == null || !there.is(s.getBlock()))
					extra.put(head, s.setValue(BlockStateProperties.BED_PART, BedPart.HEAD));
			}
		}
		extra.forEach(this::put);
	}

	// ------------------------------------------------------------------ tests

	/** Parses a "tests" array on its own (used for library metadata). Invalid tests are skipped. */
	public static List<BuildPlan.Test> parseTests(JsonArray arr) {
		PlanParser p = new PlanParser();
		List<BuildPlan.Test> out = new ArrayList<>();
		for (JsonElement e : arr) {
			try {
				out.add(p.parseTest(e.getAsJsonObject()));
			} catch (Exception ignored) {
			}
		}
		return out;
	}

	private BuildPlan.Test parseTest(JsonObject t) {
		String name = str(t, "name", "test");
		String actionType = "none";
		BlockPos actionPos = null;
		if (t.has("action") && t.get("action").isJsonObject()) {
			JsonObject a = t.getAsJsonObject("action");
			actionType = str(a, "type", "none");
			if (!List.of("toggle_lever", "press_button", "power", "unpower", "none").contains(actionType))
				throw new IllegalArgumentException("unknown action type \"" + actionType + "\"");
			if (!actionType.equals("none"))
				actionPos = pos(a, "pos");
		}
		int wait = t.has("wait_ticks") ? Math.max(1, Math.min(200, t.get("wait_ticks").getAsInt())) : 6;
		List<BuildPlan.Expectation> expect = new ArrayList<>();
		JsonArray arr = t.has("expect") && t.get("expect").isJsonArray() ? t.getAsJsonArray("expect") : new JsonArray();
		for (JsonElement e : arr) {
			JsonObject o = e.getAsJsonObject();
			BlockPos p = pos(o, "pos");
			if (o.has("property"))
				expect.add(new BuildPlan.Expectation(p, o.get("property").getAsString(), o.has("equals") ? o.get("equals").getAsString() : "true", null, null));
			else if (o.has("block"))
				expect.add(new BuildPlan.Expectation(p, null, null, o.get("block").getAsString(), null));
			else if (o.has("powered"))
				expect.add(new BuildPlan.Expectation(p, null, null, null, o.get("powered").getAsBoolean()));
			else
				throw new IllegalArgumentException("an expectation needs \"property\"+\"equals\", \"block\" or \"powered\"");
		}
		return new BuildPlan.Test(name, actionType, actionPos, wait, expect);
	}

	// ------------------------------------------------------------------ helpers

	private BlockState block(JsonObject o, String key) {
		if (!o.has(key))
			throw new IllegalArgumentException("missing \"" + key + "\"");
		String v = o.get(key).getAsString();
		BlockState s = palette.get(v);
		if (s != null)
			return s;
		s = parseBlockString(v, "block \"" + v + "\"");
		if (s == null)
			throw new IllegalArgumentException("invalid block \"" + v + "\" (see the error above)");
		return s;
	}

	private BlockState parseBlockString(String v, String where) {
		if (parseCache.containsKey(v))
			return parseCache.get(v);
		BlockState s = null;
		try {
			s = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, v.trim(), false).blockState();
		} catch (CommandSyntaxException e) {
			errors.add(where + ": " + e.getMessage());
		}
		parseCache.put(v, s);
		return s;
	}

	private static BlockPos pos(JsonObject o, String key) {
		if (!o.has(key) || !o.get(key).isJsonArray())
			throw new IllegalArgumentException("missing position \"" + key + "\" (expected [x,y,z])");
		return toPos(o.getAsJsonArray(key));
	}

	private static BlockPos toPos(JsonArray a) {
		if (a.size() != 3)
			throw new IllegalArgumentException("a position must be [x,y,z], got " + a);
		return new BlockPos(a.get(0).getAsInt(), a.get(1).getAsInt(), a.get(2).getAsInt());
	}

	private static String str(JsonObject o, String key, String def) {
		return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
	}

	public static class PlanException extends Exception {
		public final List<String> problems;

		public PlanException(List<String> problems) {
			super(String.join("; ", problems));
			this.problems = problems;
		}
	}
}
