package net.mcreator.aibuilder.builder.gen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;

import net.mcreator.aibuilder.AibuilderMod;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Big builds from parts (task C). {@link #plan} resolves a layout ({@link Layout}) into plan JSON with one "compose" op that
 * lists every part with its box, rotation and generator request; {@link #place} (called by the plan parser) generates the
 * parts, puts them together and applies the seam rules:
 * <ol>
 * <li>overlapping voxels: solid beats air; between two solids the part listed first wins, except that a wall, door or window
 * beats a roof block (stairs/slabs above a part's wall top);</li>
 * <li>attached parts are snapped flush to their target (sharing one wall) and get a 1x2 doorway through the shared wall at the
 * middle of the contact face (3x3 for gates), with floor on both sides;</li>
 * <li>roof blocks that end up inside another part's box are removed;</li>
 * <li>all parts stand on y = 0, except parts stacked "up" on another part.</li>
 * </ol>
 * Walls and paths are drawn by Java (procedural), never inside a generated part. Every part's seed is the build's seed plus a
 * number from its id, so an edit that changes one part regenerates only that part; the others come out identical.
 */
public final class ComposedBuild {
	private static final ExecutorService POOL = Executors.newFixedThreadPool(2, r -> {
		Thread t = new Thread(r, "AIBuilder-compose");
		t.setDaemon(true);
		return t;
	});

	private ComposedBuild() {
	}

	public record Planned(String json, List<String> notes, int parts, String template) {
	}

	/** Seed of one part: the build's seed plus a stable number from the part id. */
	public static long seed(long base, String id) {
		return base + (id.hashCode() & 0x3ff);
	}

	/** Plan JSON for a spec with a layout. Throws IllegalArgumentException with a reason the player can read. */
	public static Planned plan(JsonObject spec, JsonObject layout, String text, long baseSeed) {
		int floors = spec.has("floors") && spec.get("floors").isJsonPrimitive() ? spec.get("floors").getAsInt() : 1;
		Layout.Resolved r = Layout.resolve(layout, Layout.str(spec, "kind"), floors);
		JsonObject style = spec.has("style") && spec.get("style").isJsonObject() ? spec.getAsJsonObject("style") : new JsonObject();
		JsonArray parts = new JsonArray();
		int generated = 0;
		for (Layout.Part p : r.parts()) {
			JsonObject o = new JsonObject();
			o.addProperty("id", p.id);
			o.addProperty("kind", p.kind);
			if (p.procedural) {
				JsonArray runs = new JsonArray();
				for (int[] run : p.runs) {
					JsonArray a = new JsonArray();
					for (int v : run)
						a.add(v);
					runs.add(a);
				}
				o.add("runs", runs);
				o.addProperty("height", p.height);
				o.addProperty("thickness", p.thickness);
			} else {
				generated++;
				JsonArray box = new JsonArray();
				for (int v : new int[]{p.x, p.y, p.z, p.w, p.d})
					box.add(v);
				o.add("box", box);
				o.addProperty("rotation", p.rotation);
				o.addProperty("floors", p.floors);
				if (p.anchor != null) {
					o.addProperty("anchor", p.anchor);
					if (p.near)
						o.addProperty("near", true);
					else if (p.side != null)
						o.addProperty("side", p.side);
				}
				// the generator works in the part's own frame (unrotated footprint)
				boolean turned = p.rotation == 90 || p.rotation == 270;
				JsonObject ps = new JsonObject();
				ps.addProperty("kind", p.kind.equals("keep") ? "castle" : p.kind);
				JsonArray fp = new JsonArray();
				fp.add(turned ? p.d : p.w);
				fp.add(turned ? p.w : p.d);
				ps.add("footprint", fp);
				ps.addProperty("floors", p.floors);
				ps.addProperty("roof", p.roof);
				JsonArray feats = new JsonArray();
				p.features.forEach(feats::add);
				ps.add("features", feats);
				ps.add("style", style.deepCopy());
				JsonObject gen = GeneratedBuild.generateOp(ps, prompt(r.template(), p), seed(baseSeed, p.id));
				gen.getAsJsonArray("size").set(1, new com.google.gson.JsonPrimitive(Layout.height(p)));
				o.add("generate", gen);
			}
			parts.add(o);
		}
		JsonArray arches = new JsonArray();
		for (int[] a : r.arches()) {
			JsonArray x = new JsonArray();
			for (int v : a)
				x.add(v);
			arches.add(x);
		}
		JsonObject op = new JsonObject();
		op.addProperty("op", "compose");
		op.addProperty("template", r.template());
		op.add("style", style.deepCopy());
		op.add("parts", parts);
		op.add("arches", arches);
		String kind = Layout.str(spec, "kind");
		String name = "composed " + (r.template().equals("free") ? kind.isEmpty() ? "build" : kind : r.template().replace('_', ' '));
		JsonObject root = new JsonObject();
		root.addProperty("name", name);
		root.addProperty("design", "composed (" + r.template() + ", " + r.parts().size() + " parts): " + text);
		JsonArray ops = new JsonArray();
		ops.add(op);
		root.add("ops", ops);
		return new Planned(root.toString(), r.notes(), r.parts().size(), r.template());
	}

	private static String prompt(String template, Layout.Part p) {
		String kind = p.kind.equals("keep") ? "castle keep" : p.kind;
		String base = switch (template) {
			case "castle" -> p.kind.equals("keep") ? kind : "castle " + kind;
			case "village_row" -> "village " + kind;
			default -> kind;
		};
		return p.features.isEmpty() ? base : base + " with " + String.join(", ", p.features).replace('_', ' ');
	}

	// ------------------------------------------------------------------ generation

	/** Generates every part of a compose op in parallel (fills the generator cache). Call off the server thread. */
	public static void warm(JsonObject op) {
		VoxelGenerator g = VoxelGenerator.get();
		if (g == null || !op.has("parts"))
			return;
		long t0 = System.nanoTime();
		List<Future<?>> jobs = new ArrayList<>();
		for (JsonElement e : op.getAsJsonArray("parts")) {
			JsonObject p = e.getAsJsonObject();
			if (!p.has("generate"))
				continue;
			VoxelGenerator.Request req = VoxelGenerator.request(p.getAsJsonObject("generate"));
			jobs.add(POOL.submit(() -> {
				g.generate(req);
				return null;
			}));
		}
		for (Future<?> f : jobs)
			try {
				f.get();
			} catch (Exception ex) {
				AibuilderMod.LOGGER.warn("[AIBuilder] composed part failed to generate: {}", ex.toString());
			}
		AibuilderMod.LOGGER.info("[AIBuilder] Generated {} composed parts in {} ms", jobs.size(), (System.nanoTime() - t0) / 1_000_000);
	}

	// ------------------------------------------------------------------ assembly

	private static final class Placed {
		final String id;
		final int floors;
		int x0, z0, x1, z1, y0, y1;
		final LinkedHashMap<BlockPos, BlockState> blocks = new LinkedHashMap<>();
		boolean gate;

		Placed(String id, int floors) {
			this.id = id;
			this.floors = floors;
		}

		boolean contains(int x, int z) {
			return x >= x0 && x <= x1 && z >= z0 && z <= z1;
		}

		boolean contains(BlockPos p) {
			return contains(p.getX(), p.getZ()) && p.getY() >= y0 && p.getY() <= y1;
		}

		boolean roof(BlockPos p, BlockState s) {
			return (s.getBlock() instanceof StairBlock || s.getBlock() instanceof SlabBlock) && p.getY() >= y0 + floors * 4 + 1;
		}
	}

	/** Builds the blocks of a compose op (positions in the build frame). Throws IllegalArgumentException on generator problems. */
	public static LinkedHashMap<BlockPos, BlockState> place(JsonObject op) {
		VoxelGenerator gen = VoxelGenerator.get();
		if (gen == null)
			throw new IllegalArgumentException(VoxelGenerator.loadError());
		Map<String, String> style = new HashMap<>();
		if (op.has("style") && op.get("style").isJsonObject())
			for (Map.Entry<String, JsonElement> e : op.getAsJsonObject("style").entrySet())
				if (e.getValue().isJsonPrimitive())
					style.put(e.getKey(), e.getValue().getAsString());
		String floorMat = VoxelDecoder.material(style.getOrDefault("floor", ""), "spruce_planks");

		// 1. generate, rotate and position every generated part (attached parts snap to their target)
		Map<String, Placed> placed = new LinkedHashMap<>();
		List<JsonObject> procedural = new ArrayList<>();
		List<String[]> joints = new ArrayList<>();
		for (JsonElement e : op.getAsJsonArray("parts")) {
			JsonObject p = e.getAsJsonObject();
			String id = p.get("id").getAsString();
			if (!p.has("generate")) {
				procedural.add(p);
				continue;
			}
			JsonObject genOp = p.getAsJsonObject("generate");
			VoxelGenerator.Request req = VoxelGenerator.request(genOp);
			VoxelGenerator.Grid grid;
			try {
				grid = gen.generate(req);
			} catch (ai.onnxruntime.OrtException ex) {
				throw new IllegalArgumentException("the voxel generator failed on " + id + ": " + ex.getMessage());
			}
			boolean water = VoxelDecoder.wantsWater(genOp, req);
			VoxelDecoder.Result r = VoxelDecoder.decode(gen, grid, req.sx(), req.sy(), req.sz(), style, water, water && VoxelDecoder.isFountain(req));
			if (r.blocks().isEmpty())
				continue;
			int rot = p.has("rotation") ? p.get("rotation").getAsInt() : 0;
			Rotation rotation = switch (rot) {
				case 90 -> Rotation.CLOCKWISE_90;
				case 180 -> Rotation.CLOCKWISE_180;
				case 270 -> Rotation.COUNTERCLOCKWISE_90;
				default -> Rotation.NONE;
			};
			LinkedHashMap<BlockPos, BlockState> local = new LinkedHashMap<>();
			int mx = Integer.MAX_VALUE, mz = Integer.MAX_VALUE, Mx = Integer.MIN_VALUE, Mz = Integer.MIN_VALUE, My = 0;
			for (Map.Entry<BlockPos, BlockState> b : r.blocks().entrySet()) {
				BlockPos q = b.getKey().rotate(rotation);
				local.put(q, b.getValue().rotate(rotation));
				mx = Math.min(mx, q.getX());
				mz = Math.min(mz, q.getZ());
				Mx = Math.max(Mx, q.getX());
				Mz = Math.max(Mz, q.getZ());
				My = Math.max(My, q.getY());
			}
			int aw = Mx - mx + 1, ad = Mz - mz + 1;
			JsonArray box = p.getAsJsonArray("box");
			int bx = box.get(0).getAsInt(), by = box.get(1).getAsInt(), bz = box.get(2).getAsInt(), bw = box.get(3).getAsInt(), bd = box.get(4).getAsInt();
			int ox = bx + (bw - aw) / 2, oz = bz + (bd - ad) / 2, oy = by;
			String anchor = p.has("anchor") ? p.get("anchor").getAsString() : null;
			String side = p.has("side") ? p.get("side").getAsString() : null;
			Placed t = anchor == null ? null : placed.get(anchor);
			if (t != null && side != null) {
				int tcx = (t.x0 + t.x1) / 2, tcz = (t.z0 + t.z1) / 2;
				switch (side) {
					case "south" -> oz = t.z1;
					case "north" -> oz = t.z0 - ad + 1;
					case "east" -> ox = t.x1;
					case "west" -> ox = t.x0 - aw + 1;
					case "up" -> oy = t.y0 + t.floors * 4 + 1;
					default -> {
					}
				}
				// stay centred on the target along the contact face, unless the template put it elsewhere (wings at the ends)
				boolean templated = id.startsWith("wing_");
				if (!templated && (side.equals("south") || side.equals("north") || side.equals("up")))
					ox = tcx - aw / 2;
				if (!templated && (side.equals("east") || side.equals("west") || side.equals("up")))
					oz = tcz - ad / 2;
				if (templated)
					ox = id.equals("wing_east") ? t.x1 - aw + 1 : t.x0;
				if (!side.equals("up"))
					joints.add(new String[]{anchor, id, side});
			}
			Placed pl = new Placed(id, p.has("floors") ? p.get("floors").getAsInt() : 1);
			pl.gate = p.get("kind").getAsString().equals("gate");
			pl.x0 = ox;
			pl.z0 = oz;
			pl.x1 = ox + aw - 1;
			pl.z1 = oz + ad - 1;
			pl.y0 = oy;
			pl.y1 = oy + My;
			for (Map.Entry<BlockPos, BlockState> b : local.entrySet())
				pl.blocks.put(b.getKey().offset(ox - mx, oy, oz - mz), b.getValue());
			placed.put(id, pl);
		}

		// 2. merge: first listed wins, except walls/doors/windows beat roofs
		LinkedHashMap<BlockPos, BlockState> out = new LinkedHashMap<>();
		Map<BlockPos, Placed> owner = new HashMap<>();
		for (Placed pl : placed.values())
			for (Map.Entry<BlockPos, BlockState> b : pl.blocks.entrySet()) {
				BlockPos pos = b.getKey();
				BlockState s = b.getValue();
				BlockState old = out.get(pos);
				if (old != null) {
					Placed o = owner.get(pos);
					if (!(o.roof(pos, old) && !pl.roof(pos, s)))
						continue;
				}
				out.put(pos, s);
				owner.put(pos, pl);
			}

		// 3. roof blocks inside another part's box go
		out.entrySet().removeIf(en -> {
			Placed o = owner.get(en.getKey());
			if (o == null || !o.roof(en.getKey(), en.getValue()))
				return false;
			for (Placed other : placed.values())
				if (other != o && other.contains(en.getKey()))
					return true;
			return false;
		});

		// 4. walls and paths (never inside a generated part)
		BlockState wall = VoxelDecoder.block(VoxelDecoder.material(style.getOrDefault("wall", ""), "stone_bricks"));
		BlockState crenel = VoxelDecoder.block(VoxelDecoder.material(style.getOrDefault("accent", ""), "cobblestone"));
		BlockState path = VoxelDecoder.block("dirt_path");
		for (JsonObject p : procedural) {
			boolean isPath = p.get("kind").getAsString().equals("path");
			int h = p.has("height") ? p.get("height").getAsInt() : 4;
			for (JsonElement re : p.getAsJsonArray("runs")) {
				JsonArray run = re.getAsJsonArray();
				int x0 = run.get(0).getAsInt(), z0 = run.get(1).getAsInt(), x1 = run.get(2).getAsInt(), z1 = run.get(3).getAsInt();
				for (int x = x0; x <= x1; x++)
					for (int z = z0; z <= z1; z++) {
						final int fx = x, fz = z;
						if (placed.values().stream().anyMatch(pl -> pl.contains(fx, fz)))
							continue;
						if (isPath) {
							out.putIfAbsent(new BlockPos(x, 0, z), path);
							continue;
						}
						for (int y = 0; y < h; y++)
							out.putIfAbsent(new BlockPos(x, y, z), wall);
						boolean edge = x == x0 || x == x1 || z == z0 || z == z1;
						if (edge && (x + z) % 2 == 0)
							out.putIfAbsent(new BlockPos(x, h, z), crenel);
					}
			}
		}

		// 5. doorways between attached parts, gate arches through walls
		BlockState air = Blocks.AIR.defaultBlockState(), floor = VoxelDecoder.block(floorMat);
		for (String[] j : joints) {
			Placed a = placed.get(j[0]), b = placed.get(j[1]);
			if (a == null || b == null)
				continue;
			boolean alongZ = j[2].equals("south") || j[2].equals("north");
			int lo = alongZ ? Math.max(a.x0, b.x0) : Math.max(a.z0, b.z0), hi = alongZ ? Math.min(a.x1, b.x1) : Math.min(a.z1, b.z1);
			if (hi - lo < 2)
				continue; // they barely touch: no room for a door
			int c = (lo + hi) / 2;
			int contact = switch (j[2]) {
				case "south" -> b.z0;
				case "north" -> b.z1;
				case "east" -> b.x0;
				default -> b.x1;
			};
			boolean wide = a.gate || b.gate;
			int half = wide ? 1 : 0, top = wide ? 3 : 2, y0 = Math.max(a.y0, b.y0);
			for (int w = -half; w <= half; w++)
				for (int d = -2; d <= 2; d++) {
					int x = alongZ ? c + w : contact + d, z = alongZ ? contact + d : c + w;
					boolean through = Math.abs(d) <= 1 || out.containsKey(new BlockPos(x, y0 + 1, z)) && !out.get(new BlockPos(x, y0 + 1, z)).isAir();
					if (!through)
						continue;
					for (int y = y0 + 1; y <= y0 + top; y++)
						out.put(new BlockPos(x, y, z), air);
					BlockPos f = new BlockPos(x, y0, z);
					if (!out.containsKey(f) || out.get(f).isAir())
						out.put(f, floor);
				}
		}
		for (JsonElement ae : op.getAsJsonArray("arches")) {
			JsonArray a = ae.getAsJsonArray();
			int cx = a.get(0).getAsInt(), z0 = a.get(1).getAsInt(), z1 = a.get(2).getAsInt(), half = a.get(3).getAsInt() / 2;
			for (int x = cx - half; x <= cx + half; x++)
				for (int z = z0; z <= z1; z++) {
					for (int y = 1; y <= 3; y++)
						if (out.containsKey(new BlockPos(x, y, z)))
							out.put(new BlockPos(x, y, z), air);
				}
		}
		return out;
	}

	/** For logs: "castle, 11 parts". */
	public static String describe(@Nullable JsonObject op) {
		if (op == null)
			return "";
		return Layout.str(op, "template") + ", " + (op.has("parts") ? op.getAsJsonArray("parts").size() : 0) + " parts";
	}
}
