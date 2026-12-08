package net.mcreator.aibuilder.builder.gen;

import com.google.gson.JsonObject;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.*;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.train.VoxelExporter.Kind;
import net.mcreator.aibuilder.builder.train.VoxelExporter.Shape;

import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * Turns a generated grid (shape / orientation / slot classes) into blocks in the plan frame (+x east, +z south, front = south, y = 0 ground).
 * Material slots get a role from their geometry (the same rules VoxelExporter uses: roof, floor, frame, glass, wall, accent) and the role's
 * block comes from the style palette; each shape then picks that material's variant (oak_planks + stairs -> oak_stairs).
 * Fixed shapes get a default block (torch, lantern, chest...). Liquids become water where they are contained (a floor below and blocks
 * or water on all four sides inside the box); redstone, plants and unknown blocks are left out.
 */
public final class VoxelDecoder {
	public static final List<String> ROLES = List.of("wall", "roof", "floor", "frame", "glass", "accent");
	/** Empty cells added around the requested box before the clean-up (room for entrance steps). */
	public static final int PAD = 3;
	private static final Map<String, String> DEFAULT_STYLE = Map.of("wall", "oak_planks", "roof", "spruce_planks", "floor", "spruce_planks",
			"frame", "oak_log", "glass", "glass", "accent", "cobblestone");
	private static final String[] MATERIAL_SUFFIXES = {"_stairs", "_slab", "_fence_gate", "_fence", "_wall", "_trapdoor", "_door", "_pane", "_carpet", "_sign"};

	private VoxelDecoder() {
	}

	/** Words that ask for water: pools, fountains, ponds (the decoder then fills the largest open-top basin, see generatorPoolFill). */
	public static final java.util.regex.Pattern WATER_WORDS = java.util.regex.Pattern.compile(
			"\\b(pool|pools|swimming|fountain|fountains|pond|ponds|basin|moat|aquarium|bath|water)\\b");
	private static final java.util.regex.Pattern FOUNTAIN_WORD = java.util.regex.Pattern.compile("\\bfountains?\\b");

	/** True if a generator op asks for a water build (uses explicit op "water" flag when present, else prompt/tag words). */
	public static boolean wantsWater(JsonObject op, VoxelGenerator.Request req) {
		if (op.has("water") && op.get("water").isJsonPrimitive())
			return op.get("water").getAsBoolean();
		return wantsWater(req.prompt(), req.words());
	}

	/** True if a generator request asks for a fountain (as opposed to a flat pool). */
	public static boolean isFountain(VoxelGenerator.Request req) {
		for (String w : req.words())
			if (w.equalsIgnoreCase("fountain"))
				return true;
		return FOUNTAIN_WORD.matcher(req.prompt().toLowerCase(Locale.ROOT)).find();
	}

	/** True if a generator request asks for water. */
	public static boolean wantsWater(String prompt, List<String> words) {
		if (WATER_WORDS.matcher(prompt.toLowerCase(Locale.ROOT)).find())
			return true;
		for (String w : words)
			if (WATER_WORDS.matcher(w.toLowerCase(Locale.ROOT)).find())
				return true;
		return false;
	}

	public static Result decode(VoxelGenerator gen, VoxelGenerator.Grid g, int sx, int sy, int sz, Map<String, String> style) {
		return decode(gen, g, sx, sy, sz, style, false, false);
	}

	public static Result decode(VoxelGenerator gen, VoxelGenerator.Grid g, int sx, int sy, int sz, Map<String, String> style, boolean water) {
		return decode(gen, g, sx, sy, sz, style, water, false);
	}

	/** The result: blocks keyed by position (minimum corner at 0,0,0), plus what each slot became. */
	public record Result(LinkedHashMap<BlockPos, BlockState> blocks, Map<Integer, String> slotRoles, int dropped) {
	}

	/**
	 * @param style    role -> block id (any of wall, roof, floor, frame, glass, accent, bed); missing roles use defaults.
	 * @param water    the request asks for water (pool, fountain): with generatorPoolFill the largest open-top basin is filled
	 * @param fountain true for fountains (when carving a basin, leaves a central spout pillar)
	 */
	public static Result decode(VoxelGenerator gen, VoxelGenerator.Grid g, int sx, int sy, int sz, Map<String, String> style, boolean water, boolean fountain) {
		int G = g.size();
		sx = Math.max(1, Math.min(G, sx));
		sy = Math.max(1, Math.min(G, sy));
		sz = Math.max(1, Math.min(G, sz));
		int ox = (G - sx) / 2, oz = (G - sz) / 2; // where data.py centres a build of this size
		Shape[] shapeOf = new Shape[gen.shapes.size()];
		for (int i = 0; i < shapeOf.length; i++) {
			try {
				shapeOf[i] = Shape.valueOf(gen.shapes.get(i).split(":")[0].toUpperCase(Locale.ROOT));
			} catch (IllegalArgumentException e) {
				shapeOf[i] = Shape.OTHER;
			}
		}

		// the requested box as shape names and orientation strings, cleaned up (stairs, floating pieces, furniture indoors), with PAD empty
		// cells around it so the clean-up has room for entrance steps (positions are re-anchored at the end anyway)
		int bx = sx + 2 * PAD, bz = sz + 2 * PAD;
		int cells = bx * sy * bz;
		String[] shapeName = new String[cells], orientStr = new String[cells];
		int[] slotAt = new int[cells];
		Arrays.fill(shapeName, "AIR");
		Arrays.fill(orientStr, "");
		for (int y = 0; y < sy; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++) {
					int i = g.index(x + ox, y, z + oz), j = (y * bz + z + PAD) * bx + x + PAD;
					int sh = g.shape()[i] & 0xff;
					shapeName[j] = (sh < shapeOf.length ? shapeOf[sh] : Shape.OTHER).name();
					int o = g.orient()[i];
					orientStr[j] = o < gen.orientations.size() ? gen.orientations.get(o) : "";
					slotAt[j] = g.slot()[i] & 0xff;
				}
		sx = bx;
		sz = bz;
		AIBuilderConfig cfg = AIBuilderConfig.get();
		boolean fill = water && cfg.generatorPoolFill;
		if (cfg.generatorCleanup || fill) {
			String[] before = shapeName.clone();
			GridCleanup gc = new GridCleanup(sx, sy, sz, shapeName, orientStr, gen.orientations);
			GridCleanup.Stats st;
			if (fill)
				st = gc.runWater(fountain); // a pool or fountain: no entrance, furniture or ladders
			else
				st = gc.run(GridCleanup.DEFAULT_FURNITURE);
			fillSlots(sx, sy, sz, before, shapeName, slotAt);
			AibuilderMod.LOGGER.debug("[AIBuilder] Generator clean-up: {}", st);
		}

		// collect voxels inside the requested box, per slot
		record Vox(BlockPos pos, Shape shape, String orient, int slot) {
		}
		List<Vox> voxels = new ArrayList<>();
		List<BlockPos> liquids = new ArrayList<>();
		Map<Integer, List<Vox>> bySlot = new TreeMap<>();
		for (int y = 0; y < sy; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++) {
					int j = (y * sz + z) * sx + x;
					Shape shape = Shape.valueOf(shapeName[j]);
					if (shape == Shape.AIR)
						continue;
					if (shape == Shape.LIQUID) {
						liquids.add(new BlockPos(x, y, z));
						continue;
					}
					Vox v = new Vox(new BlockPos(x, y, z), shape, orientStr[j], slotAt[j]);
					voxels.add(v);
					bySlot.computeIfAbsent(v.slot, k -> new ArrayList<>()).add(v);
				}
		int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
		for (Vox v : voxels) {
			minY = Math.min(minY, v.pos.getY());
			maxY = Math.max(maxY, v.pos.getY());
		}

		// roles for material slots, most common slot first (slots are numbered by count in training, but count again here)
		List<Integer> slots = new ArrayList<>(bySlot.keySet());
		slots.sort(Comparator.comparingInt((Integer k) -> -bySlot.get(k).size()).thenComparingInt(k -> k));
		Map<Integer, String> roleOf = new LinkedHashMap<>();
		boolean wallTaken = false;
		for (int k : slots) {
			List<Vox> vs = bySlot.get(k);
			int n = vs.size(), stairsSlabs = 0, bottom = 0, pillars = 0, panes = 0, material = 0;
			double ySum = 0;
			for (Vox v : vs) {
				if (v.shape.kind == Kind.MATERIAL)
					material++;
				if (v.shape == Shape.STAIRS || v.shape == Shape.SLAB)
					stairsSlabs++;
				if (v.shape == Shape.PILLAR)
					pillars++;
				if (v.shape == Shape.PANE)
					panes++;
				if (v.pos.getY() == minY)
					bottom++;
				ySum += v.pos.getY();
			}
			String role;
			if (2 * material < n)
				role = "fixed";
			else if (2 * panes >= n)
				role = "glass";
			else if (2 * stairsSlabs >= n && ySum / n - minY >= (maxY - minY) * 2.0 / 3)
				role = "roof";
			else if (2 * bottom >= n)
				role = "floor";
			else if (2 * pillars >= n)
				role = "frame";
			else {
				role = wallTaken ? "accent" : "wall";
				wallTaken = true;
			}
			roleOf.put(k, role);
		}

		Map<String, String> materials = new HashMap<>();
		for (String r : ROLES)
			materials.put(r, material(style.getOrDefault(r, ""), DEFAULT_STYLE.get(r)));
		String bed = style.getOrDefault("bed", "red_bed");
		if (!bed.endsWith("_bed"))
			bed = bed + "_bed";
		if (!exists(bed))
			bed = "red_bed";

		LinkedHashMap<BlockPos, BlockState> out = new LinkedHashMap<>();
		int dropped = 0;
		for (Vox v : voxels) {
			String role = roleOf.getOrDefault(v.slot, "wall");
			String mat = materials.get(v.shape == Shape.PANE ? "glass" : role.equals("fixed") ? "wall" : role); // panes are windows
			BlockState s = switch (v.shape.kind) {
				case MATERIAL -> variant(mat, v.shape, v.orient);
				case BED -> v.orient.contains("part=head") ? null : block(bed);
				case FIXED -> fixed(v.shape, v.orient);
				default -> null;
			};
			if (s == null) {
				dropped++;
				continue;
			}
			if (v.shape == Shape.DOOR && v.orient.contains("half=upper"))
				continue; // the parser adds upper halves (and bed heads) itself
			out.put(v.pos, orient(s, v.orient));
		}
		// the parser adds bed heads and upper door halves; drop the piece if that spot is already taken
		Iterator<Map.Entry<BlockPos, BlockState>> it = out.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<BlockPos, BlockState> e = it.next();
			BlockState s = e.getValue();
			BlockPos other = s.getBlock() instanceof BedBlock ? e.getKey().relative(s.getValue(BlockStateProperties.HORIZONTAL_FACING))
					: s.getBlock() instanceof DoorBlock ? e.getKey().above() : null;
			if (other != null && out.containsKey(other)) {
				it.remove();
				dropped++;
			}
		}
		dropped += dropUnsupported(out);
		// water last, and only where it stays put
		Set<BlockPos> wet = containedWater(out, liquids, sx, sz);
		dropped += liquids.size() - wet.size();
		BlockState waterState = Blocks.WATER.defaultBlockState();
		for (BlockPos p : liquids)
			if (wet.contains(p))
				out.put(p, waterState);
		return new Result(faceSouth(out), roleOf, dropped);
	}

	/** Liquid cells that have a floor (the ground, a sturdy block or water) below and a sturdy block or water on each side inside the box. */
	static Set<BlockPos> containedWater(Map<BlockPos, BlockState> solid, List<BlockPos> liquids, int sx, int sz) {
		Set<BlockPos> wet = new HashSet<>(liquids);
		boolean changed = true;
		while (changed) {
			changed = false;
			Iterator<BlockPos> it = wet.iterator();
			while (it.hasNext()) {
				BlockPos p = it.next();
				boolean ok = p.getY() == 0 || wet.contains(p.below()) || holds(solid.get(p.below()), Direction.UP);
				for (Direction d : Direction.Plane.HORIZONTAL) {
					if (!ok)
						break;
					BlockPos n = p.relative(d);
					ok = n.getX() >= 0 && n.getZ() >= 0 && n.getX() < sx && n.getZ() < sz && (wet.contains(n) || holds(solid.get(n), d.getOpposite()));
				}
				if (!ok) {
					it.remove();
					changed = true;
				}
			}
		}
		return wet;
	}

	private static boolean holds(@Nullable BlockState s, Direction face) {
		return s != null && s.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, face);
	}

	/** Cells the clean-up turned into a wall block or furniture take the material slot of a wall neighbour, or slot 0. */
	private static void fillSlots(int sx, int sy, int sz, String[] before, String[] after, int[] slot) {
		int[][] d = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}, {0, -1, 0}};
		for (int y = 0; y < sy; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++) {
					int j = (y * sz + z) * sx + x;
					if (before[j].equals(after[j]))
						continue;
					if (after[j].equals("AIR") || !after[j].equals("FULL")) {
						if (before[j].equals("AIR"))
							slot[j] = 0; // new furniture: fixed blocks need no material
						continue;
					}
					for (int[] k : d) {
						int xx = x + k[0], yy = y + k[1], zz = z + k[2];
						if (xx < 0 || yy < 0 || zz < 0 || xx >= sx || yy >= sy || zz >= sz)
							continue;
						int jj = (yy * sz + zz) * sx + xx;
						if (after[jj].equals("FULL") && before[jj].equals("FULL")) {
							slot[j] = slot[jj];
							break;
						}
					}
				}
	}

	// ------------------------------------------------------------------ blocks

	/** Full-block material for a style value: "oak" -> oak_planks, "spruce_stairs" -> spruce_planks, "stone_brick" -> stone_bricks. */
	static String material(String value, String fallback) {
		String v = value.trim().toLowerCase(Locale.ROOT).replace("minecraft:", "").replace(' ', '_');
		if (v.isEmpty())
			return fallback;
		String base = v;
		for (String suf : MATERIAL_SUFFIXES)
			if (base.endsWith(suf)) {
				base = base.substring(0, base.length() - suf.length());
				break;
			}
		for (String c : new String[]{base, base + "_planks", base + "s", base + "_block"})
			if (exists(c) && fullBlock(c))
				return c;
		return fallback;
	}

	/** The material's block of a given shape, or a sensible default if the material has none. */
	static @Nullable BlockState variant(String mat, Shape shape, String orient) {
		String base = mat.endsWith("_planks") ? mat.substring(0, mat.length() - 7)
				: mat.endsWith("_bricks") ? mat.substring(0, mat.length() - 1)
				: mat.endsWith("_tiles") ? mat.substring(0, mat.length() - 1)
				: mat.endsWith("_block") ? mat.substring(0, mat.length() - 6) : mat;
		String wood = mat.endsWith("_planks") ? base : "oak";
		return switch (shape) {
			case FULL -> block(mat);
			case STAIRS -> first(base + "_stairs", mat + "_stairs", "oak_stairs");
			case SLAB -> first(base + "_slab", mat + "_slab", "oak_slab");
			case FENCE -> first(base + "_fence", wood + "_fence");
			case FENCE_GATE -> first(base + "_fence_gate", wood + "_fence_gate");
			case WALL -> first(base + "_wall", mat + "_wall", "cobblestone_wall");
			case PANE -> first(mat + "_pane", mat.contains("glass") ? "glass_pane" : "iron_bars");
			case DOOR -> first(wood + "_door");
			case TRAPDOOR -> first(wood + "_trapdoor");
			case CARPET -> first(mat.endsWith("_wool") ? mat.replace("_wool", "_carpet") : "", "white_carpet");
			case SIGN -> first(orient.contains("facing=") ? wood + "_wall_sign" : wood + "_sign");
			case BANNER -> null;
			case LEAVES -> first(mat.endsWith("_leaves") ? mat : "", "oak_leaves");
			case PILLAR -> mat.endsWith("_log") || mat.endsWith("_wood") || block(mat).hasProperty(BlockStateProperties.AXIS) ? block(mat) : first(wood + "_log");
			case SNOW_LAYER -> first("snow");
			default -> block(mat);
		};
	}

	static @Nullable BlockState fixed(Shape shape, String orient) {
		boolean facing = orient.contains("facing=");
		return switch (shape) {
			case TORCH -> first(facing ? "wall_torch" : "torch");
			case LANTERN -> first("lantern");
			case LADDER -> first("ladder");
			case CONTAINER -> first(facing ? "chest" : "barrel");
			case WORKSTATION -> first(facing ? "furnace" : "crafting_table");
			case DECOR -> first("flower_pot");
			case CHAIN_ROD -> first("iron_chain", "chain");
			default -> null; // redstone, plants, liquids, scaffolding, other: leave them out
		};
	}

	/** Applies "facing=north,half=bottom,..." where the block has those properties; double chests become single. */
	static BlockState orient(BlockState s, String orient) {
		if (!orient.isEmpty())
			for (String kv : orient.split(",")) {
				int eq = kv.indexOf('=');
				if (eq > 0)
					s = setProperty(s, kv.substring(0, eq), kv.substring(eq + 1));
			}
		if (s.hasProperty(BlockStateProperties.CHEST_TYPE))
			s = s.setValue(BlockStateProperties.CHEST_TYPE, ChestType.SINGLE);
		if (s.hasProperty(BlockStateProperties.BED_PART))
			s = s.setValue(BlockStateProperties.BED_PART, BedPart.FOOT);
		if (s.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF))
			s = s.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER);
		return s;
	}

	private static BlockState setProperty(BlockState s, String name, String value) {
		net.minecraft.world.level.block.state.properties.Property<?> p = s.getBlock().getStateDefinition().getProperty(name);
		return p == null ? s : with(s, p, value);
	}

	private static <T extends Comparable<T>> BlockState with(BlockState s, net.minecraft.world.level.block.state.properties.Property<T> p, String value) {
		return p.getValue(value).map(v -> s.setValue(p, v)).orElse(s);
	}

	/** Removes blocks that would pop off (torches, ladders, carpets, buttons...) until nothing changes. */
	static int dropUnsupported(Map<BlockPos, BlockState> m) {
		int removed = 0;
		boolean changed = true;
		while (changed) {
			changed = false;
			Iterator<Map.Entry<BlockPos, BlockState>> it = m.entrySet().iterator();
			while (it.hasNext()) {
				Map.Entry<BlockPos, BlockState> e = it.next();
				if (!supported(m, e.getKey(), e.getValue())) {
					it.remove();
					removed++;
					changed = true;
				}
			}
		}
		return removed;
	}

	private static boolean supported(Map<BlockPos, BlockState> m, BlockPos p, BlockState s) {
		Block b = s.getBlock();
		if (b instanceof WallTorchBlock || b instanceof LadderBlock || b instanceof WallSignBlock) {
			Direction f = s.getValue(BlockStateProperties.HORIZONTAL_FACING);
			return sturdy(m, p.relative(f.getOpposite()), f);
		}
		if (b instanceof BaseTorchBlock || b instanceof CarpetBlock || b instanceof DoorBlock || b instanceof FlowerPotBlock)
			return sturdy(m, p.below(), Direction.UP);
		if (b instanceof LanternBlock)
			return s.getValue(BlockStateProperties.HANGING) ? m.containsKey(p.above()) : sturdy(m, p.below(), Direction.UP) || m.containsKey(p.below());
		return true;
	}

	private static boolean sturdy(Map<BlockPos, BlockState> m, BlockPos p, Direction face) {
		BlockState s = m.get(p);
		if (s == null)
			return p.getY() < 0; // below the build: ground
		return s.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, face);
	}

	/** Rotates the build so its door side faces south (the plan frame's front), then moves its minimum corner to 0,0,0. */
	static LinkedHashMap<BlockPos, BlockState> faceSouth(LinkedHashMap<BlockPos, BlockState> m) {
		if (m.isEmpty())
			return m;
		int x0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z0 = Integer.MAX_VALUE, z1 = Integer.MIN_VALUE;
		for (BlockPos p : m.keySet()) {
			x0 = Math.min(x0, p.getX());
			x1 = Math.max(x1, p.getX());
			z0 = Math.min(z0, p.getZ());
			z1 = Math.max(z1, p.getZ());
		}
		double[] dist = new double[4]; // south, west, north, east
		int doors = 0;
		for (Map.Entry<BlockPos, BlockState> e : m.entrySet())
			if (e.getValue().getBlock() instanceof DoorBlock) {
				BlockPos p = e.getKey();
				dist[0] += z1 - p.getZ();
				dist[1] += p.getX() - x0;
				dist[2] += p.getZ() - z0;
				dist[3] += x1 - p.getX();
				doors++;
			}
		Rotation rot = Rotation.NONE;
		if (doors > 0) {
			int best = 0;
			for (int i = 1; i < 4; i++)
				if (dist[i] < dist[best])
					best = i;
			// BlockPos.rotate(CLOCKWISE_90) maps east -> south, so: west -> CCW90, north -> 180, east -> CW90
			rot = switch (best) {
				case 1 -> Rotation.COUNTERCLOCKWISE_90;
				case 2 -> Rotation.CLOCKWISE_180;
				case 3 -> Rotation.CLOCKWISE_90;
				default -> Rotation.NONE;
			};
		}
		LinkedHashMap<BlockPos, BlockState> rotated = new LinkedHashMap<>();
		int mx = Integer.MAX_VALUE, my = Integer.MAX_VALUE, mz = Integer.MAX_VALUE;
		for (Map.Entry<BlockPos, BlockState> e : m.entrySet()) {
			BlockPos p = e.getKey().rotate(rot);
			rotated.put(p, e.getValue().rotate(rot));
			mx = Math.min(mx, p.getX());
			my = Math.min(my, p.getY());
			mz = Math.min(mz, p.getZ());
		}
		LinkedHashMap<BlockPos, BlockState> out = new LinkedHashMap<>();
		BlockPos shift = new BlockPos(-mx, -my, -mz);
		// bottom-up, so supports come first when Jen places them
		rotated.entrySet().stream().sorted(Comparator.comparingInt((Map.Entry<BlockPos, BlockState> e) -> e.getKey().getY()))
				.forEach(e -> out.put(e.getKey().offset(shift), e.getValue()));
		return out;
	}

	static @Nullable BlockState first(String... ids) {
		for (String id : ids)
			if (!id.isEmpty() && exists(id))
				return block(id);
		return null;
	}

	static BlockState block(String id) {
		return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(id)).defaultBlockState();
	}

	static boolean exists(String id) {
		Identifier i = Identifier.tryParse("minecraft:" + id);
		return i != null && BuiltInRegistries.BLOCK.getOptional(i).isPresent();
	}

	private static boolean fullBlock(String id) {
		return block(id).isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
	}
}
