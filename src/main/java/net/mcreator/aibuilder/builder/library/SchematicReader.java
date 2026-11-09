package net.mcreator.aibuilder.builder.library;

import com.mojang.serialization.Dynamic;

import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.BlockStateData;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads the schematic formats redstone builders share and turns them into a block map:
 * <ul>
 * <li>.litematic - Litematica (all regions merged)</li>
 * <li>.schem - Sponge schematic v1/v2/v3 (WorldEdit, FAWE, Amulet...)</li>
 * <li>.schematic - legacy MCEdit/WorldEdit (pre-1.13 numeric ids, converted with the game's own flattening table)</li>
 * <li>.nbt - vanilla structure block files</li>
 * </ul>
 * Block states from older game versions are upgraded with Minecraft's DataFixer (e.g. grass -> short_grass).
 * Block entity contents (chest items, sign text...) are not imported.
 */
public final class SchematicReader {
	/** Data version of 17w47a, the snapshot that introduced "the flattening" - the format BlockStateData produces. */
	private static final int FLATTENING_DATA_VERSION = 1451;

	public record Result(Map<BlockPos, BlockState> blocks, String name, String author, String description, List<String> warnings) {
	}

	private final List<String> warnings = new ArrayList<>();
	private final Set<String> unknown = new LinkedHashSet<>();
	private final Map<String, BlockState> cache = new HashMap<>();
	private final int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();

	private SchematicReader() {
	}

	public static boolean isSupported(Path file) {
		String n = file.getFileName().toString().toLowerCase(Locale.ROOT);
		return n.endsWith(".litematic") || n.endsWith(".schem") || n.endsWith(".schematic") || n.endsWith(".nbt");
	}

	public static Result read(Path file) throws IOException {
		CompoundTag root = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
		String n = file.getFileName().toString();
		String base = n.contains(".") ? n.substring(0, n.lastIndexOf('.')) : n;
		return new SchematicReader().readTag(root, n.toLowerCase(Locale.ROOT), base);
	}

	Result readTag(CompoundTag root, String fileName, String baseName) throws IOException {
		Map<BlockPos, BlockState> blocks;
		String name = baseName, author = "", description = "";
		if (fileName.endsWith(".litematic") || root.contains("Regions")) {
			CompoundTag meta = root.getCompoundOrEmpty("Metadata");
			name = meta.getStringOr("Name", baseName);
			author = meta.getStringOr("Author", "");
			description = meta.getStringOr("Description", "");
			blocks = readLitematic(root);
		} else if (root.contains("Schematic") || root.contains("Palette") || root.contains("BlockData")) {
			CompoundTag s = root.getCompound("Schematic").orElse(root);
			CompoundTag meta = s.getCompoundOrEmpty("Metadata");
			name = meta.getStringOr("Name", baseName);
			author = meta.getStringOr("Author", "");
			blocks = readSponge(s);
		} else if (root.contains("Blocks") && root.contains("Data")) {
			blocks = readLegacy(root);
		} else if (root.contains("palette") || root.contains("palettes")) {
			blocks = readStructure(root);
		} else {
			throw new IOException("Unrecognised schematic format (expected .litematic, .schem, .schematic or structure .nbt)");
		}
		if (!unknown.isEmpty())
			warnings.add("Unknown blocks replaced by air: " + String.join(", ", unknown));
		return new Result(normalize(blocks), name, author, description, warnings);
	}

	// ------------------------------------------------------------------ Litematica

	private Map<BlockPos, BlockState> readLitematic(CompoundTag root) {
		int dataVersion = root.getIntOr("MinecraftDataVersion", currentVersion);
		CompoundTag regions = root.getCompoundOrEmpty("Regions");
		Map<BlockPos, BlockState> out = new LinkedHashMap<>();
		for (String regionName : regions.keySet()) {
			CompoundTag r = regions.getCompoundOrEmpty(regionName);
			BlockPos pos = vec(r.getCompoundOrEmpty("Position"));
			BlockPos size = vec(r.getCompoundOrEmpty("Size"));
			int sx = Math.abs(size.getX()), sy = Math.abs(size.getY()), sz = Math.abs(size.getZ());
			// negative sizes mean the region extends towards negative coordinates from Position
			BlockPos min = new BlockPos(pos.getX() + (size.getX() < 0 ? size.getX() + 1 : 0), pos.getY() + (size.getY() < 0 ? size.getY() + 1 : 0),
					pos.getZ() + (size.getZ() < 0 ? size.getZ() + 1 : 0));
			ListTag paletteTag = r.getListOrEmpty("BlockStatePalette");
			BlockState[] palette = new BlockState[paletteTag.size()];
			for (int i = 0; i < palette.length; i++)
				palette[i] = fromStateTag(paletteTag.getCompoundOrEmpty(i), dataVersion);
			long[] data = r.getLongArray("BlockStates").orElse(new long[0]);
			int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, palette.length - 1)));
			long mask = (1L << bits) - 1L;
			long volume = (long) sx * sy * sz;
			for (long i = 0; i < volume; i++) {
				long startOffset = i * bits;
				int startIdx = (int) (startOffset >> 6);
				int endIdx = (int) (((i + 1) * bits - 1) >> 6);
				int bitOffset = (int) (startOffset & 63);
				if (endIdx >= data.length)
					break;
				long value = startIdx == endIdx ? (data[startIdx] >>> bitOffset) & mask : ((data[startIdx] >>> bitOffset) | (data[endIdx] << (64 - bitOffset))) & mask;
				if (value >= palette.length)
					continue;
				int x = (int) (i % sx), z = (int) ((i / sx) % sz), y = (int) (i / ((long) sx * sz));
				out.put(min.offset(x, y, z), palette[(int) value]);
			}
		}
		return out;
	}

	// ------------------------------------------------------------------ Sponge .schem

	private Map<BlockPos, BlockState> readSponge(CompoundTag s) {
		int version = s.getIntOr("Version", 2);
		int dataVersion = s.getIntOr("DataVersion", 1519); // v1 files predate DataVersion; 1519 = 1.13
		int w = s.getIntOr("Width", 0), h = s.getIntOr("Height", 0), l = s.getIntOr("Length", 0);
		CompoundTag paletteTag;
		byte[] data;
		if (version >= 3) {
			CompoundTag b = s.getCompoundOrEmpty("Blocks");
			paletteTag = b.getCompoundOrEmpty("Palette");
			data = b.getByteArray("Data").orElse(new byte[0]);
		} else {
			paletteTag = s.getCompoundOrEmpty("Palette");
			data = s.getByteArray("BlockData").orElse(new byte[0]);
		}
		Map<Integer, BlockState> palette = new HashMap<>();
		for (String key : paletteTag.keySet())
			palette.put(paletteTag.getIntOr(key, 0), fromStateString(key, dataVersion));
		Map<BlockPos, BlockState> out = new LinkedHashMap<>();
		int index = 0, i = 0;
		while (i < data.length) {
			// varint
			int value = 0, shift = 0;
			byte b;
			do {
				b = data[i++];
				value |= (b & 0x7F) << shift;
				shift += 7;
			} while ((b & 0x80) != 0 && i < data.length);
			int y = index / (w * l), z = (index % (w * l)) / w, x = index % w;
			BlockState st = palette.getOrDefault(value, Blocks.AIR.defaultBlockState());
			if (y < h)
				out.put(new BlockPos(x, y, z), st);
			index++;
		}
		return out;
	}

	// ------------------------------------------------------------------ legacy MCEdit .schematic

	private Map<BlockPos, BlockState> readLegacy(CompoundTag root) {
		int w = root.getIntOr("Width", 0), h = root.getIntOr("Height", 0), l = root.getIntOr("Length", 0);
		byte[] ids = root.getByteArray("Blocks").orElse(new byte[0]);
		byte[] meta = root.getByteArray("Data").orElse(new byte[0]);
		byte[] add = root.getByteArray("AddBlocks").orElse(null);
		String materials = root.getStringOr("Materials", "Alpha");
		if (!materials.equalsIgnoreCase("Alpha"))
			warnings.add("Materials '" + materials + "' is not Alpha; block ids may be wrong.");
		Map<BlockPos, BlockState> out = new LinkedHashMap<>();
		for (int y = 0; y < h; y++)
			for (int z = 0; z < l; z++)
				for (int x = 0; x < w; x++) {
					int i = (y * l + z) * w + x;
					if (i >= ids.length)
						continue;
					int id = ids[i] & 0xFF;
					if (add != null && (i >> 1) < add.length)
						id |= ((i & 1) == 0 ? (add[i >> 1] & 0x0F) : ((add[i >> 1] >> 4) & 0x0F)) << 8;
					int data = i < meta.length ? meta[i] & 0x0F : 0;
					String key = "legacy:" + id + ":" + data;
					BlockState st = cache.get(key);
					if (st == null) {
						Dynamic<?> flat = BlockStateData.getTag(id << 4 | data);
						Tag tag = flat.convert(NbtOps.INSTANCE).getValue();
						st = tag instanceof CompoundTag ct ? fromStateTag(ct, FLATTENING_DATA_VERSION) : Blocks.AIR.defaultBlockState();
						cache.put(key, st);
					}
					out.put(new BlockPos(x, y, z), st);
				}
		warnings.add("Legacy .schematic (pre-1.13): block states were converted automatically; check rails, stairs and redstone orientation.");
		return out;
	}

	// ------------------------------------------------------------------ vanilla structure .nbt

	private Map<BlockPos, BlockState> readStructure(CompoundTag root) {
		int dataVersion = root.getIntOr("DataVersion", currentVersion);
		ListTag paletteTag = root.contains("palette") ? root.getListOrEmpty("palette") : root.getListOrEmpty("palettes").getListOrEmpty(0);
		BlockState[] palette = new BlockState[paletteTag.size()];
		for (int i = 0; i < palette.length; i++)
			palette[i] = fromStateTag(paletteTag.getCompoundOrEmpty(i), dataVersion);
		Map<BlockPos, BlockState> out = new LinkedHashMap<>();
		ListTag list = root.getListOrEmpty("blocks");
		for (int i = 0; i < list.size(); i++) {
			CompoundTag b = list.getCompoundOrEmpty(i);
			ListTag p = b.getListOrEmpty("pos");
			int state = b.getIntOr("state", 0);
			if (p.size() < 3 || state < 0 || state >= palette.length)
				continue;
			BlockState st = palette[state];
			if (st.is(Blocks.STRUCTURE_VOID))
				continue; // "leave unchanged"
			out.put(new BlockPos(p.getIntOr(0, 0), p.getIntOr(1, 0), p.getIntOr(2, 0)), st);
		}
		return out;
	}

	// ------------------------------------------------------------------ block state conversion

	/** "minecraft:repeater[facing=north,delay=2]" -> state, upgraded from {@code dataVersion}. */
	private BlockState fromStateString(String s, int dataVersion) {
		String key = dataVersion + "|" + s;
		BlockState cached = cache.get(key);
		if (cached != null)
			return cached;
		CompoundTag tag = new CompoundTag();
		int bracket = s.indexOf('[');
		tag.putString("Name", bracket < 0 ? s : s.substring(0, bracket));
		if (bracket >= 0 && s.endsWith("]")) {
			CompoundTag props = new CompoundTag();
			for (String kv : s.substring(bracket + 1, s.length() - 1).split(",")) {
				int eq = kv.indexOf('=');
				if (eq > 0)
					props.putString(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
			}
			tag.put("Properties", props);
		}
		BlockState st = fromStateTag(tag, dataVersion);
		cache.put(key, st);
		return st;
	}

	/** {Name, Properties} compound -> state, upgraded with the DataFixer when it comes from an older version. */
	private BlockState fromStateTag(CompoundTag tag, int dataVersion) {
		CompoundTag t = tag;
		if (dataVersion < currentVersion) {
			try {
				Dynamic<Tag> fixed = DataFixers.getDataFixer().update(References.BLOCK_STATE, new Dynamic<>(NbtOps.INSTANCE, tag), dataVersion, currentVersion);
				if (fixed.getValue() instanceof CompoundTag ct)
					t = ct;
			} catch (Exception e) {
				warnings.add("Could not upgrade " + tag + ": " + e.getMessage());
			}
		}
		String name = t.getStringOr("Name", "minecraft:air");
		Identifier id = Identifier.tryParse(name);
		if (id == null || BuiltInRegistries.BLOCK.getOptional(id).isEmpty()) {
			unknown.add(name);
			return Blocks.AIR.defaultBlockState();
		}
		return NbtUtils.readBlockState(BuiltInRegistries.BLOCK, t);
	}

	private static BlockPos vec(CompoundTag t) {
		return new BlockPos(t.getIntOr("x", 0), t.getIntOr("y", 0), t.getIntOr("z", 0));
	}

	/** Moves the design so its minimum corner is (0,0,0). */
	private static Map<BlockPos, BlockState> normalize(Map<BlockPos, BlockState> in) {
		int mx = Integer.MAX_VALUE, my = Integer.MAX_VALUE, mz = Integer.MAX_VALUE;
		for (BlockPos p : in.keySet()) {
			mx = Math.min(mx, p.getX());
			my = Math.min(my, p.getY());
			mz = Math.min(mz, p.getZ());
		}
		if (in.isEmpty())
			return in;
		Map<BlockPos, BlockState> out = new LinkedHashMap<>();
		for (Map.Entry<BlockPos, BlockState> e : in.entrySet())
			out.put(e.getKey().offset(-mx, -my, -mz), e.getValue());
		return out;
	}

	/** For debugging / tests: "minecraft:repeater[...]" style string of a state. */
	public static String str(BlockState s) {
		return BlockStateParser.serialize(s);
	}
}
