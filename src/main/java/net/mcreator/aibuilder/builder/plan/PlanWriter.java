package net.mcreator.aibuilder.builder.plan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes a block map (+ tests) as plan JSON in the same format the model produces: a palette and a "layers" grid.
 * Used for captured designs, imported schematics shown to the model, and training data.
 */
public final class PlanWriter {
	/** Palette characters; '.', '_' and ' ' are reserved by the layers format. */
	private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!#$%&*+-/:;<=>?@^~|()[]{}";
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	private PlanWriter() {
	}

	public static JsonObject toJson(String name, String design, Map<BlockPos, BlockState> blocks, List<BuildPlan.Test> tests) {
		JsonObject root = new JsonObject();
		root.addProperty("design", design == null ? "" : design);
		root.addProperty("name", name);

		// palette: most common states get the first letters
		Map<BlockState, Integer> counts = new LinkedHashMap<>();
		for (BlockState s : blocks.values())
			counts.merge(s, 1, Integer::sum);
		List<BlockState> order = counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).map(Map.Entry::getKey).toList();
		JsonObject palette = new JsonObject();
		JsonArray ops = new JsonArray();
		Map<BlockState, Character> key = new LinkedHashMap<>();
		boolean airUsed = false;
		for (BlockState s : order) {
			if (s.isAir() && s.is(net.minecraft.world.level.block.Blocks.AIR)) {
				airUsed = true;
				continue; // air is "_" in layers
			}
			if (key.size() >= CHARS.length())
				break;
			char c = CHARS.charAt(key.size());
			key.put(s, c);
			palette.addProperty(String.valueOf(c), BlockStateParser.serialize(s));
		}

		if (!blocks.isEmpty()) {
			int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
			for (BlockPos p : blocks.keySet()) {
				minX = Math.min(minX, p.getX());
				minY = Math.min(minY, p.getY());
				minZ = Math.min(minZ, p.getZ());
				maxX = Math.max(maxX, p.getX());
				maxY = Math.max(maxY, p.getY());
				maxZ = Math.max(maxZ, p.getZ());
			}
			JsonArray layers = new JsonArray();
			for (int y = minY; y <= maxY; y++) {
				JsonArray rows = new JsonArray();
				for (int z = minZ; z <= maxZ; z++) {
					StringBuilder row = new StringBuilder();
					for (int x = minX; x <= maxX; x++) {
						BlockState s = blocks.get(new BlockPos(x, y, z));
						if (s == null)
							row.append('.');
						else if (s.is(net.minecraft.world.level.block.Blocks.AIR))
							row.append('_');
						else {
							Character c = key.get(s);
							row.append(c == null ? '.' : c); // overflow states are written below
						}
					}
					rows.add(row.toString().replaceAll("[.]+$", ""));
				}
				layers.add(rows);
			}
			JsonObject op = new JsonObject();
			op.addProperty("op", "layers");
			JsonArray origin = new JsonArray();
			origin.add(minX);
			origin.add(minY);
			origin.add(minZ);
			op.add("origin", origin);
			op.add("layers", layers);
			ops.add(op);

			// states that did not fit in the palette (very large designs)
			Map<BlockState, JsonArray> overflow = new LinkedHashMap<>();
			for (Map.Entry<BlockPos, BlockState> e : blocks.entrySet())
				if (!e.getValue().is(net.minecraft.world.level.block.Blocks.AIR) && !key.containsKey(e.getValue()))
					overflow.computeIfAbsent(e.getValue(), k -> new JsonArray()).add(pos(e.getKey()));
			overflow.forEach((s, positions) -> {
				JsonObject o = new JsonObject();
				o.addProperty("op", "blocks");
				o.addProperty("block", BlockStateParser.serialize(s));
				o.add("positions", positions);
				ops.add(o);
			});
		}
		root.add("palette", palette);
		root.add("ops", ops);

		if (tests != null && !tests.isEmpty())
			root.add("tests", testsJson(tests));
		return root;
	}

	public static String toJsonString(String name, String design, Map<BlockPos, BlockState> blocks, List<BuildPlan.Test> tests) {
		return GSON.toJson(toJson(name, design, blocks, tests));
	}

	public static JsonArray testsJson(List<BuildPlan.Test> tests) {
		JsonArray arr = new JsonArray();
		for (BuildPlan.Test t : tests) {
			JsonObject o = new JsonObject();
			o.addProperty("name", t.name());
			JsonObject action = new JsonObject();
			action.addProperty("type", t.actionType());
			if (t.actionPos() != null)
				action.add("pos", pos(t.actionPos()));
			o.add("action", action);
			o.addProperty("wait_ticks", t.waitTicks());
			JsonArray ex = new JsonArray();
			for (BuildPlan.Expectation e : t.expect()) {
				JsonObject eo = new JsonObject();
				eo.add("pos", pos(e.pos()));
				if (e.property() != null) {
					eo.addProperty("property", e.property());
					eo.addProperty("equals", e.equals());
				} else if (e.block() != null)
					eo.addProperty("block", e.block());
				else
					eo.addProperty("powered", Boolean.TRUE.equals(e.powered()));
				ex.add(eo);
			}
			o.add("expect", ex);
			arr.add(o);
		}
		return arr;
	}

	private static JsonArray pos(BlockPos p) {
		JsonArray a = new JsonArray();
		a.add(p.getX());
		a.add(p.getY());
		a.add(p.getZ());
		return a;
	}
}
