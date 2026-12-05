package net.mcreator.aibuilder.builder.train;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.piston.MovingPistonBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Property;

import net.mcreator.aibuilder.builder.library.BlueprintLibrary;
import net.mcreator.aibuilder.builder.plan.BuildPlan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;

/**
 * Voxel training export (roadmap Phase A). Splits every block of a build into three channels:
 * shape (fixed vocabulary), orientation (global append-only vocabulary in training/voxels/vocab.json) and material slot
 * (per-sample style palette), plus a lossless block-state channel. Channels are packed like .litematic
 * (bits = max(2, ceil(log2 n)), values may span longs, index = (y*sizeZ + z)*sizeX + x).
 * Every build gives 8 samples: mirror (none / LEFT_RIGHT) then rotation 0/90/180/270, done with BlockState.mirror/rotate.
 * Export only: nothing here changes how Jen builds.
 */
public final class VoxelExporter {
	/** Shape classes. Order is the vocabulary; append only. */
	public enum Shape {
		AIR(Kind.NONE), STAIRS(Kind.MATERIAL), SLAB(Kind.MATERIAL), FENCE(Kind.MATERIAL), FENCE_GATE(Kind.MATERIAL), WALL(Kind.MATERIAL),
		PANE(Kind.MATERIAL), DOOR(Kind.MATERIAL), TRAPDOOR(Kind.MATERIAL), CARPET(Kind.MATERIAL), SIGN(Kind.MATERIAL), BANNER(Kind.MATERIAL),
		BED(Kind.BED), LEAVES(Kind.MATERIAL), CHAIN_ROD(Kind.FIXED), PILLAR(Kind.MATERIAL), LADDER(Kind.FIXED), TORCH(Kind.FIXED),
		LANTERN(Kind.FIXED), CONTAINER(Kind.FIXED), WORKSTATION(Kind.FIXED), DECOR(Kind.FIXED), REDSTONE_INPUT(Kind.FIXED),
		REDSTONE(Kind.FIXED), PLANT(Kind.FIXED), LIQUID(Kind.FIXED), SNOW_LAYER(Kind.MATERIAL), SCAFFOLDING(Kind.FIXED), FULL(Kind.MATERIAL),
		OTHER(Kind.FIXED);

		public final Kind kind;

		Shape(Kind kind) {
			this.kind = kind;
		}
	}

	/** material: swappable by a style palette; bed: its own category (needed for survival builds), colour swappable; fixed: exact block. */
	public enum Kind {
		NONE, MATERIAL, BED, FIXED
	}

	/** Block-state properties kept as orientation; everything else is recomputed from neighbours or reset when building. */
	private static final Set<String> ORIENT_PROPS = Set.of("facing", "axis", "half", "type", "part", "hinge", "face", "rotation", "hanging",
			"vertical_direction");
	private static final String[] SUFFIXES = {"_wall_hanging_sign", "_hanging_sign", "_wall_sign", "_wall_banner", "_fence_gate", "_stairs", "_slab",
			"_wall", "_fence", "_trapdoor", "_door", "_pane", "_bars", "_carpet", "_banner", "_sign"};
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** What a sample was made from. */
	public record Cond(String prompt, String tier, List<String> tags, String source) {
	}

	private VoxelExporter() {
	}

	public static Path dir() {
		return BlueprintLibrary.trainingDir().resolve("voxels");
	}

	// ------------------------------------------------------------------ classification

	public static Shape shapeOf(BlockState s) {
		Block b = s.getBlock();
		if (s.isAir())
			return Shape.AIR;
		if (b instanceof StairBlock)
			return Shape.STAIRS;
		if (b instanceof SlabBlock)
			return Shape.SLAB;
		if (b instanceof FenceBlock)
			return Shape.FENCE;
		if (b instanceof FenceGateBlock)
			return Shape.FENCE_GATE;
		if (b instanceof WallBlock)
			return Shape.WALL;
		if (b instanceof IronBarsBlock)
			return Shape.PANE;
		if (b instanceof DoorBlock)
			return Shape.DOOR;
		if (b instanceof TrapDoorBlock)
			return Shape.TRAPDOOR;
		if (b instanceof CarpetBlock || b instanceof MossyCarpetBlock)
			return Shape.CARPET;
		if (b instanceof SignBlock)
			return Shape.SIGN;
		if (b instanceof AbstractBannerBlock)
			return Shape.BANNER;
		if (b instanceof BedBlock)
			return Shape.BED;
		if (b instanceof LeavesBlock)
			return Shape.LEAVES;
		if (b instanceof ChainBlock || b instanceof RodBlock)
			return Shape.CHAIN_ROD;
		if (b instanceof RotatedPillarBlock)
			return Shape.PILLAR;
		if (b instanceof LadderBlock)
			return Shape.LADDER;
		if (b instanceof RedStoneWireBlock || b instanceof DiodeBlock || b instanceof RedstoneTorchBlock || b instanceof RedstoneLampBlock
				|| b instanceof PistonBaseBlock || b instanceof PistonHeadBlock || b instanceof MovingPistonBlock || b instanceof ObserverBlock
				|| b instanceof DispenserBlock || b instanceof HopperBlock || b instanceof BaseRailBlock || b instanceof TargetBlock
				|| b instanceof NoteBlock || b instanceof DaylightDetectorBlock || b instanceof PoweredBlock || b instanceof CopperBulbBlock)
			return Shape.REDSTONE;
		if (b instanceof BaseTorchBlock)
			return Shape.TORCH;
		if (b instanceof LanternBlock)
			return Shape.LANTERN;
		if (b instanceof AbstractChestBlock || b instanceof BarrelBlock || b instanceof ShulkerBoxBlock)
			return Shape.CONTAINER;
		if (b instanceof CraftingTableBlock || b instanceof AbstractFurnaceBlock || b instanceof AnvilBlock || b instanceof StonecutterBlock
				|| b instanceof LoomBlock || b instanceof LecternBlock || b instanceof GrindstoneBlock || b instanceof CartographyTableBlock
				|| b instanceof BrewingStandBlock || b instanceof EnchantingTableBlock || b instanceof AbstractCauldronBlock || b instanceof ComposterBlock)
			return Shape.WORKSTATION;
		if (b instanceof FlowerPotBlock || b instanceof AbstractSkullBlock || b instanceof DecoratedPotBlock || b instanceof AbstractCandleBlock
				|| b instanceof CakeBlock || b instanceof ShelfBlock || b instanceof CampfireBlock || b instanceof BellBlock || b instanceof ChiseledBookShelfBlock)
			return Shape.DECOR;
		if (b instanceof LeverBlock || b instanceof ButtonBlock || b instanceof BasePressurePlateBlock || b instanceof TripWireHookBlock)
			return Shape.REDSTONE_INPUT;
		if (b instanceof VegetationBlock || b instanceof GrowingPlantBlock || b instanceof SugarCaneBlock || b instanceof CactusBlock
				|| b instanceof VineBlock || b instanceof BambooStalkBlock || b instanceof BambooSaplingBlock)
			return Shape.PLANT;
		if (b instanceof LiquidBlock)
			return Shape.LIQUID;
		if (b instanceof SnowLayerBlock)
			return Shape.SNOW_LAYER;
		if (b instanceof ScaffoldingBlock)
			return Shape.SCAFFOLDING;
		if (s.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))
			return Shape.FULL;
		return Shape.OTHER;
	}

	/** Palette key of a block: its canonical full-block material, its own id for fixed blocks and beds. */
	static String materialOf(BlockState s, Shape shape, Set<String> warnings) {
		String id = BuiltInRegistries.BLOCK.getKey(s.getBlock()).getPath();
		if (shape.kind != Kind.MATERIAL || shape == Shape.FULL || shape == Shape.PILLAR || shape == Shape.LEAVES)
			return id;
		if (shape == Shape.SNOW_LAYER)
			return "snow_block";
		String base = id;
		for (String suf : SUFFIXES)
			if (id.endsWith(suf)) {
				base = id.substring(0, id.length() - suf.length());
				break;
			}
		for (String c : new String[]{base + "_planks", base + "s", base, base + "_block", base + "_wool"})
			if (exists(c))
				return c;
		warnings.add("no full-block material for " + id);
		return id;
	}

	private static boolean exists(String path) {
		Identifier i = Identifier.tryParse("minecraft:" + path);
		return i != null && BuiltInRegistries.BLOCK.getOptional(i).isPresent();
	}

	static String orientationOf(BlockState s) {
		List<String> parts = new ArrayList<>();
		for (Property<?> p : s.getProperties())
			if (ORIENT_PROPS.contains(p.getName()))
				parts.add(p.getName() + "=" + valueName(s, p));
		Collections.sort(parts);
		return String.join(",", parts);
	}

	private static <T extends Comparable<T>> String valueName(BlockState s, Property<T> p) {
		return p.getName(s.getValue(p));
	}

	// ------------------------------------------------------------------ export

	/** Writes the 8 augmented samples of one build to training/voxels/&lt;file&gt;. Returns the number of lines written (0 if empty). */
	public static synchronized int export(BuildPlan plan, Cond cond, String id, String file) throws IOException {
		Map<BlockPos, BlockState> base = new LinkedHashMap<>();
		plan.blocks.forEach((p, s) -> {
			if (!s.isAir())
				base.put(p, s);
		});
		if (base.isEmpty())
			return 0;

		// palette from the unaugmented build (counts are the same in every augmentation)
		Set<String> warnings = new LinkedHashSet<>();
		Map<String, int[]> count = new HashMap<>(); // key -> [count]
		Map<String, Kind> kindOf = new HashMap<>();
		Map<String, List<Map.Entry<BlockPos, Shape>>> members = new HashMap<>();
		int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
		for (BlockPos p : base.keySet()) {
			minY = Math.min(minY, p.getY());
			maxY = Math.max(maxY, p.getY());
		}
		JsonObject features = new JsonObject();
		Map<String, Integer> feat = new TreeMap<>();
		for (Map.Entry<BlockPos, BlockState> e : base.entrySet()) {
			BlockState s = e.getValue();
			Shape sh = shapeOf(s);
			String key = materialOf(s, sh, warnings);
			count.computeIfAbsent(key, k -> new int[1])[0]++;
			kindOf.putIfAbsent(key, sh.kind);
			members.computeIfAbsent(key, k -> new ArrayList<>()).add(Map.entry(e.getKey(), sh));
			if (sh == Shape.BED && s.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT)
				feat.merge("beds", 1, Integer::sum);
			else if (sh == Shape.DOOR && s.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER)
				feat.merge("doors", 1, Integer::sum);
			else if (sh == Shape.CONTAINER || sh == Shape.WORKSTATION)
				feat.merge(sh.name().toLowerCase(Locale.ROOT) + "s", 1, Integer::sum);
			else if (sh == Shape.TORCH || sh == Shape.LANTERN || s.getLightEmission() > 0)
				feat.merge("lights", 1, Integer::sum);
		}
		feat.forEach(features::addProperty);
		List<String> keys = new ArrayList<>(count.keySet());
		keys.sort(Comparator.<String>comparingInt(k -> -count.get(k)[0]).thenComparing(k -> k));
		Map<String, Integer> slotOf = new HashMap<>();
		JsonArray palette = new JsonArray();
		boolean wallTaken = false;
		for (int i = 0; i < keys.size(); i++) {
			String k = keys.get(i);
			slotOf.put(k, i + 1);
			JsonObject o = new JsonObject();
			o.addProperty("slot", i + 1);
			o.addProperty("block", k);
			o.addProperty("kind", kindOf.get(k).name().toLowerCase(Locale.ROOT));
			String role;
			if (kindOf.get(k) == Kind.FIXED)
				role = "fixed";
			else if (kindOf.get(k) == Kind.BED)
				role = "bed";
			else {
				role = role(k, members.get(k), minY, maxY);
				if (role.equals("wall")) {
					role = wallTaken ? "accent" : "wall";
					wallTaken = true;
				}
			}
			o.addProperty("role", role);
			o.addProperty("count", count.get(k)[0]);
			palette.add(o);
		}

		JsonObject condJson = new JsonObject();
		condJson.addProperty("prompt", cond.prompt());
		condJson.addProperty("tier", cond.tier());
		JsonArray tags = new JsonArray();
		cond.tags().forEach(tags::add);
		condJson.add("tags", tags);
		condJson.addProperty("source", cond.source());
		condJson.add("features", features);

		Vocab vocab = Vocab.load();
		StringBuilder out = new StringBuilder();
		for (Mirror m : new Mirror[]{Mirror.NONE, Mirror.LEFT_RIGHT})
			for (Rotation r : new Rotation[]{Rotation.NONE, Rotation.CLOCKWISE_90, Rotation.CLOCKWISE_180, Rotation.COUNTERCLOCKWISE_90}) {
				Map<BlockPos, BlockState> t = new HashMap<>();
				int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
				for (Map.Entry<BlockPos, BlockState> e : base.entrySet()) {
					BlockPos p = e.getKey();
					if (m == Mirror.LEFT_RIGHT)
						p = new BlockPos(p.getX(), p.getY(), -p.getZ());
					p = p.rotate(r);
					t.put(p, e.getValue().mirror(m).rotate(r));
					x0 = Math.min(x0, p.getX());
					y0 = Math.min(y0, p.getY());
					z0 = Math.min(z0, p.getZ());
					x1 = Math.max(x1, p.getX());
					y1 = Math.max(y1, p.getY());
					z1 = Math.max(z1, p.getZ());
				}
				int sx = x1 - x0 + 1, sy = y1 - y0 + 1, sz = z1 - z0 + 1, n = sx * sy * sz;
				int[] shape = new int[n], orient = new int[n], slot = new int[n], state = new int[n];
				List<String> states = new ArrayList<>(List.of("minecraft:air"));
				Map<String, Integer> stateIdx = new HashMap<>(Map.of("minecraft:air", 0));
				for (int y = 0; y < sy; y++)
					for (int z = 0; z < sz; z++)
						for (int x = 0; x < sx; x++) {
							BlockState s = t.get(new BlockPos(x + x0, y + y0, z + z0));
							if (s == null)
								continue;
							int i = (y * sz + z) * sx + x;
							Shape sh = shapeOf(s);
							shape[i] = sh.ordinal();
							orient[i] = vocab.orientation(orientationOf(s));
							slot[i] = slotOf.get(materialOf(s, sh, warnings));
							String ser = BlockStateParser.serialize(s);
							state[i] = stateIdx.computeIfAbsent(ser, k -> {
								if (!roundTrips(k, s))
									warnings.add("state does not round-trip: " + k);
								states.add(k);
								return states.size() - 1;
							});
						}
				JsonObject line = new JsonObject();
				int deg = switch (r) {
					case CLOCKWISE_90 -> 90;
					case CLOCKWISE_180 -> 180;
					case COUNTERCLOCKWISE_90 -> 270;
					default -> 0;
				};
				line.addProperty("id", id + "#r" + deg + (m == Mirror.NONE ? "" : "m"));
				line.addProperty("group", id);
				JsonObject aug = new JsonObject();
				aug.addProperty("rot", deg);
				aug.addProperty("mirror", m != Mirror.NONE);
				line.add("aug", aug);
				JsonArray size = new JsonArray();
				size.add(sx);
				size.add(sy);
				size.add(sz);
				line.add("size", size);
				line.add("shape", packed(shape, Shape.values().length));
				line.add("orient", packed(orient, vocab.orientations.size()));
				line.add("slot", packed(slot, keys.size() + 1));
				JsonObject st = packed(state, states.size());
				JsonArray sp = new JsonArray();
				states.forEach(sp::add);
				st.add("palette", sp);
				line.add("states", st);
				line.add("palette", palette);
				line.add("cond", condJson);
				JsonArray w = new JsonArray();
				warnings.forEach(w::add);
				line.add("warnings", w);
				out.append(line).append('\n');
			}
		vocab.save();
		Path f = dir().resolve(file);
		Files.createDirectories(f.getParent());
		Files.writeString(f, out, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		return 8;
	}

	/**
	 * /aibuild train voxels: rewrites voxels/library.jsonl (library designs) and voxels/verified.jsonl (training/verified_builds.jsonl).
	 * Redstone builds are skipped (they stay with library modules). distill.jsonl is left alone.
	 */
	private static final java.util.concurrent.atomic.AtomicBoolean RUNNING = new java.util.concurrent.atomic.AtomicBoolean();

	/** Runs {@link #exportAll} off the server thread (thousands of schematics take a while). False if one is already running. */
	public static boolean exportAllAsync(java.util.function.Consumer<String> say) {
		if (!RUNNING.compareAndSet(false, true))
			return false;
		say.accept("Voxel export started in the background...");
		java.util.concurrent.CompletableFuture.runAsync(() -> {
			try {
				exportAll(say);
			} catch (RuntimeException e) {
				say.accept("Voxel export failed: " + e);
			} finally {
				RUNNING.set(false);
			}
		});
		return true;
	}

	public static void exportAll(java.util.function.Consumer<String> say) {
		int[] lib = {0, 0}, ver = {0, 0}, src = {0, 0}; // builds exported, skipped
		try {
			Files.createDirectories(dir());
			Files.deleteIfExists(dir().resolve("library.jsonl"));
			Files.deleteIfExists(dir().resolve("verified.jsonl"));
			for (BlueprintLibrary.Entry e : BlueprintLibrary.all()) {
				try {
					BuildPlan p = e.plan();
					if (hasCircuit(p) || export(p, new Cond(e.description, "library", e.tags, "library:" + e.source), "lib:" + e.name, "library.jsonl") == 0)
						lib[1]++;
					else
						lib[0]++;
				} catch (IOException | RuntimeException ex) {
					lib[1]++;
					say.accept("Skipped design " + e.name + ": " + ex.getMessage());
				}
			}
			Path vb = BlueprintLibrary.trainingDir().resolve("verified_builds.jsonl");
			if (Files.exists(vb)) {
				int n = 0;
				for (String line : Files.readAllLines(vb, StandardCharsets.UTF_8)) {
					if (line.isBlank())
						continue;
					n++;
					try {
						JsonArray msgs = JsonParser.parseString(line).getAsJsonObject().getAsJsonArray("messages");
						String user = "", answer = "";
						for (var m : msgs) {
							String role = m.getAsJsonObject().get("role").getAsString();
							if (role.equals("user"))
								user = m.getAsJsonObject().get("content").getAsString();
							else if (role.equals("assistant"))
								answer = m.getAsJsonObject().get("content").getAsString();
						}
						String prompt = user.replaceFirst("^Build this: ", "");
						int cut = prompt.indexOf("\n\nLimits:");
						if (cut >= 0)
							prompt = prompt.substring(0, cut);
						BuildPlan p = net.mcreator.aibuilder.builder.plan.PlanParser.parse(answer);
						if (hasCircuit(p) || export(p, new Cond(prompt.trim(), "verified", List.of(), "verified_build"), "ver:" + n, "verified.jsonl") == 0)
							ver[1]++;
						else
							ver[0]++;
					} catch (Exception ex) {
						ver[1]++;
						say.accept("Skipped verified build " + n + ": " + ex.getMessage());
					}
				}
			}
			src = exportSources(say);
		} catch (IOException e) {
			say.accept("Voxel export failed: " + e.getMessage());
			return;
		}
		say.accept("Voxel export: " + lib[0] + " library designs, " + ver[0] + " verified builds, " + src[0] + " voxel_sources schematics (8 samples each); skipped "
				+ (lib[1] + ver[1] + src[1])
				+ " (redstone, empty or unreadable). Files in " + dir());
	}

	/**
	 * Real redstone circuitry (wire, repeaters/comparators, redstone torches, pistons, observers). Such builds stay with
	 * library modules. Houses with only buttons, plates, levers or lamps are not circuits and are exported.
	 */
	public static boolean hasCircuit(BuildPlan plan) {
		for (BlockState s : plan.blocks.values()) {
			Block b = s.getBlock();
			if (b instanceof RedStoneWireBlock || b instanceof DiodeBlock || b instanceof RedstoneTorchBlock || b instanceof PistonBaseBlock
					|| b instanceof ObserverBlock)
				return true;
		}
		return false;
	}

	private static boolean roundTrips(String serialized, BlockState s) {
		try {
			return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, serialized, false).blockState() == s;
		} catch (Exception e) {
			return false;
		}
	}

	/** Folder of extra schematics used only for voxel training (never shown to the model, unlike library/). */
	public static Path sourcesDir() {
		return BlueprintLibrary.trainingDir().resolve("voxel_sources");
	}

	/** Exports every schematic in training/voxel_sources/ to voxels/sources.jsonl. Returns {exported, skipped}. */
	private static int[] exportSources(java.util.function.Consumer<String> say) throws IOException {
		int[] r = {0, 0};
		Files.deleteIfExists(dir().resolve("sources.jsonl"));
		if (!Files.isDirectory(sourcesDir()))
			return r;
		List<Path> files;
		try (var s = Files.walk(sourcesDir(), 3)) {
			files = s.filter(Files::isRegularFile).filter(net.mcreator.aibuilder.builder.library.SchematicReader::isSupported).sorted().toList();
		}
		for (Path f : files) {
			String fn = f.getFileName().toString();
			String name = fn.substring(0, fn.lastIndexOf('.'));
			try {
				var read = net.mcreator.aibuilder.builder.library.SchematicReader.read(f);
				LinkedHashMap<BlockPos, BlockState> blocks = BlueprintLibrary.Entry.trimAir(read.blocks(), true);
				BuildPlan p = new BuildPlan(name, "", blocks, List.of(), "");
				// readable name from the file name: drop a leading hash/id prefix, decode %20 and _
				String title = java.net.URLDecoder.decode(name, StandardCharsets.UTF_8).replaceFirst("^[0-9A-Za-z]{10,12}[-_]", "").replace('_', ' ').trim();
				List<String> tags = BlueprintLibrary.keywords(title);
				// index.jsonl next to the file (written by misc/train/voxel/fetch_hf.py) gives a better prompt
				JsonObject idx = indexEntry(f);
				if (idx != null && idx.has("prompt") && !idx.get("prompt").getAsString().isBlank())
					title = idx.get("prompt").getAsString().trim();
				if (hasCircuit(p) || export(p, new Cond(title, "source", tags, "voxel_sources/" + fn), "src:" + name, "sources.jsonl") == 0)
					r[1]++;
				else
					r[0]++;
			} catch (Exception e) {
				r[1]++;
				say.accept("Skipped " + fn + ": " + e.getMessage());
			}
			if ((r[0] + r[1]) % 250 == 0)
				say.accept("... " + (r[0] + r[1]) + " of " + files.size() + " schematics");
		}
		return r;
	}

	/** The line for {@code file} in index.jsonl in the same folder ({"file": name, "prompt": ...}), or null. */
	private static @org.jspecify.annotations.Nullable JsonObject indexEntry(Path file) {
		Path idx = file.resolveSibling("index.jsonl");
		if (!Files.exists(idx))
			return null;
		try {
			for (String line : Files.readAllLines(idx, StandardCharsets.UTF_8)) {
				if (line.isBlank())
					continue;
				JsonObject o = JsonParser.parseString(line).getAsJsonObject();
				if (o.has("file") && o.get("file").getAsString().equals(file.getFileName().toString()))
					return o;
			}
		} catch (IOException | RuntimeException ignored) {
		}
		return null;
	}

	private static String role(String key, List<Map.Entry<BlockPos, Shape>> blocks, int minY, int maxY) {
		int n = blocks.size(), stairsSlabs = 0, bottom = 0, pillars = 0;
		double ySum = 0;
		for (Map.Entry<BlockPos, Shape> b : blocks) {
			Shape s = b.getValue();
			if (s == Shape.STAIRS || s == Shape.SLAB)
				stairsSlabs++;
			if (s == Shape.PILLAR)
				pillars++;
			if (b.getKey().getY() == minY)
				bottom++;
			ySum += b.getKey().getY();
		}
		if (key.contains("glass"))
			return "glass";
		if (2 * stairsSlabs >= n && ySum / n - minY >= (maxY - minY) * 2.0 / 3)
			return "roof";
		if (2 * bottom >= n)
			return "floor";
		if (2 * pillars >= n)
			return "frame";
		return "wall";
	}

	/** Packs values like .litematic: bits = max(2, ceil(log2 n)), values may span two longs. */
	static JsonObject packed(int[] values, int vocabSize) {
		int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, vocabSize - 1)));
		long[] data = new long[(int) (((long) values.length * bits + 63) / 64)];
		long mask = (1L << bits) - 1;
		for (int i = 0; i < values.length; i++) {
			long start = (long) i * bits;
			int idx = (int) (start >> 6), off = (int) (start & 63);
			long v = values[i] & mask;
			data[idx] |= v << off;
			if (off + bits > 64)
				data[idx + 1] |= v >>> (64 - off);
		}
		JsonObject o = new JsonObject();
		o.addProperty("bits", bits);
		JsonArray a = new JsonArray();
		for (long l : data)
			a.add(l);
		o.add("data", a);
		return o;
	}

	/** training/voxels/vocab.json: shape names (fixed) and orientation strings (append-only, index 0 = none). */
	private static final class Vocab {
		final List<String> orientations = new ArrayList<>();
		final Map<String, Integer> index = new HashMap<>();
		boolean changed;

		static Vocab load() throws IOException {
			Vocab v = new Vocab();
			Path f = dir().resolve("vocab.json");
			if (Files.exists(f)) {
				JsonObject o = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
				o.getAsJsonArray("orientations").forEach(e -> v.add(e.getAsString()));
			} else {
				v.add("");
				v.changed = true;
			}
			return v;
		}

		private int add(String s) {
			orientations.add(s);
			index.put(s, orientations.size() - 1);
			return orientations.size() - 1;
		}

		int orientation(String s) {
			Integer i = index.get(s);
			if (i != null)
				return i;
			changed = true;
			return add(s);
		}

		void save() throws IOException {
			if (!changed)
				return;
			JsonObject o = new JsonObject();
			o.addProperty("index_order", "(y*sizeZ + z)*sizeX + x");
			o.addProperty("packing", "litematic: bits = max(2, ceil(log2 n)), little-endian within each long, values may span two longs");
			JsonArray sh = new JsonArray();
			for (Shape s : Shape.values())
				sh.add(s.name().toLowerCase(Locale.ROOT) + ":" + s.kind.name().toLowerCase(Locale.ROOT));
			o.add("shapes", sh);
			JsonArray or = new JsonArray();
			orientations.forEach(or::add);
			o.add("orientations", or);
			Files.createDirectories(dir());
			Files.writeString(dir().resolve("vocab.json"), GSON.toJson(o), StandardCharsets.UTF_8);
		}
	}
}
