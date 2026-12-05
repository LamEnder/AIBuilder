package net.mcreator.aibuilder.builder.library;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.neoforged.fml.loading.FMLPaths;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.BlockState;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.plan.BuildPlan;
import net.mcreator.aibuilder.builder.plan.PlanParser;
import net.mcreator.aibuilder.builder.plan.PlanValidator;
import net.mcreator.aibuilder.builder.plan.PlanWriter;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Jen's library of known designs ("blueprints").
 *
 * Sources (scanned on server start and /aibuild reload):
 * - config/aibuilder/library/      - designs you teach her (/aibuild library learn) and schematics you drop in
 * - schematics/                    - Litematica's folder (read-only)
 * - config/worldedit/schematics/   - WorldEdit's folder (read-only)
 * Formats: plan .json, .litematic, .schem, .schematic, structure .nbt.
 *
 * Each design can have a sidecar config/aibuilder/library/&lt;name&gt;.meta.json with a description, tags and tests.
 * Designs with tests that passed are "verified" and are what the model is encouraged to reuse as modules.
 */
public final class BlueprintLibrary {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	public static final class Entry {
		public final String name;
		public final Path file;
		public final boolean readOnly;
		public String description = "";
		public List<String> tags = new ArrayList<>();
		public List<BuildPlan.Test> tests = new ArrayList<>();
		public boolean verified;
		public String source = "imported";
		public String author = "";
		/** Default extra rotation when building it ("none", "right", "left", "180"), so its front faces the player. */
		public String rotate = "none";
		private @Nullable BuildPlan plan;
		private @Nullable String loadError;
		public List<String> warnings = new ArrayList<>();

		Entry(String name, Path file, boolean readOnly) {
			this.name = name;
			this.file = file;
			this.readOnly = readOnly;
		}

		/** Loads (and caches) the design. Throws with a readable message if the file can't be read. */
		public synchronized BuildPlan plan() throws IOException {
			if (plan != null)
				return plan;
			if (loadError != null)
				throw new IOException(loadError);
			try {
				LinkedHashMap<BlockPos, BlockState> blocks = new LinkedHashMap<>();
				String json;
				String design = description;
				if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")) {
					BuildPlan p = PlanParser.parse(Files.readString(file, StandardCharsets.UTF_8));
					blocks.putAll(p.blocks);
					if (tests.isEmpty())
						tests = new ArrayList<>(p.tests);
					if (description.isBlank())
						description = p.design;
					design = description;
				} else {
					SchematicReader.Result r = SchematicReader.read(file);
					// tests recorded for this design use its coordinates, so only move it when it has none
					blocks.putAll(trimAir(r.blocks(), tests.isEmpty()));
					warnings = new ArrayList<>(r.warnings());
					if (description.isBlank() && !r.description().isBlank())
						description = r.description();
					if (author.isBlank())
						author = r.author();
					design = description;
				}
				json = PlanWriter.toJsonString(name, design, blocks, tests);
				plan = new BuildPlan(name, design, blocks, tests, json);
				return plan;
			} catch (PlanParser.PlanException e) {
				loadError = "Invalid design file " + file.getFileName() + ": " + String.join("; ", e.problems);
			} catch (Exception e) {
				loadError = "Could not read " + file.getFileName() + ": " + e.getMessage();
			}
			throw new IOException(loadError);
		}

		public boolean isLoaded() {
			return plan != null;
		}

		/**
		 * Schematics store their whole region, mostly air. Building that air would clear the entire region in front
		 * of the player and place the design off-centre, so keep only real blocks (the build still clears the design's
		 * own box when clearBoundingBox is on). With {@code shift}, the lowest real block also goes to y = 0 and the
		 * design's corner to x = z = 0, so it stands on the ground.
		 */
		public static LinkedHashMap<BlockPos, BlockState> trimAir(java.util.Map<BlockPos, BlockState> in, boolean shift) {
			int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
			for (java.util.Map.Entry<BlockPos, BlockState> e : in.entrySet())
				if (!e.getValue().isAir()) {
					minX = Math.min(minX, e.getKey().getX());
					minY = Math.min(minY, e.getKey().getY());
					minZ = Math.min(minZ, e.getKey().getZ());
				}
			LinkedHashMap<BlockPos, BlockState> out = new LinkedHashMap<>();
			if (minX == Integer.MAX_VALUE)
				return out;
			BlockPos off = shift ? new BlockPos(-minX, -minY, -minZ) : BlockPos.ZERO;
			for (java.util.Map.Entry<BlockPos, BlockState> e : in.entrySet())
				if (!e.getValue().isAir())
					out.put(e.getKey().offset(off), e.getValue());
			return out;
		}

		/** Inputs (levers/buttons) of the design, in its own coordinates. */
		public List<BlockPos> inputs() {
			List<BlockPos> in = new ArrayList<>();
			if (plan != null)
				plan.blocks.forEach((p, s) -> {
					if (s.getBlock() instanceof LeverBlock || s.getBlock() instanceof ButtonBlock)
						in.add(p);
				});
			return in;
		}

		public String summary() {
			String size = plan == null ? "" : " " + plan.sizeX() + "x" + plan.sizeY() + "x" + plan.sizeZ() + ", " + plan.blocks.size() + " blocks;";
			return name + (verified ? " [verified]" : "") + ":" + size + " " + (description.isBlank() ? "(no description)" : description);
		}
	}

	private static final Map<String, Entry> ENTRIES = new TreeMap<>();

	private BlueprintLibrary() {
	}

	public static Path dir() {
		return AIBuilderConfig.dir().resolve("library");
	}

	public static Path trainingDir() {
		return AIBuilderConfig.dir().resolve("training");
	}

	private static List<Path> readOnlyDirs() {
		Path game = FMLPaths.GAMEDIR.get();
		if (game == null)
			return List.of();
		return List.of(game.resolve("schematics"), game.resolve("config").resolve("worldedit").resolve("schematics"));
	}

	public static synchronized void reload() {
		ENTRIES.clear();
		try {
			Files.createDirectories(dir());
		} catch (IOException e) {
			AibuilderMod.LOGGER.error("[AIBuilder] Can't create {}", dir(), e);
		}
		// read-only folders first, so the library folder wins on name clashes
		for (Path d : readOnlyDirs())
			scan(d, true);
		scan(dir(), false);
		AibuilderMod.LOGGER.info("[AIBuilder] Blueprint library: {} designs", ENTRIES.size());
	}

	private static void scan(Path d, boolean readOnly) {
		if (!Files.isDirectory(d))
			return;
		try (Stream<Path> files = Files.walk(d, 3)) {
			files.filter(Files::isRegularFile).forEach(f -> {
				String fn = f.getFileName().toString().toLowerCase(Locale.ROOT);
				if (fn.endsWith(".meta.json"))
					return;
				if (!(SchematicReader.isSupported(f) || (!readOnly && fn.endsWith(".json"))))
					return;
				String name = normalize(fn.substring(0, fn.lastIndexOf('.')));
				Entry e = new Entry(name, f, readOnly);
				loadMeta(e);
				ENTRIES.put(name, e);
			});
		} catch (IOException e) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Could not scan {}", d, e);
		}
	}

	public static String normalize(String name) {
		return name.toLowerCase(Locale.ROOT).trim().replaceAll("[^a-z0-9_\\-]+", "_").replaceAll("^_+|_+$", "");
	}

	public static Collection<Entry> all() {
		return ENTRIES.values();
	}

	public static Set<String> names() {
		return ENTRIES.keySet();
	}

	public static @Nullable Entry get(String name) {
		return ENTRIES.get(normalize(name));
	}

	// ------------------------------------------------------------------ metadata

	private static Path metaFile(String name) {
		return dir().resolve(name + ".meta.json");
	}

	private static void loadMeta(Entry e) {
		Path f = metaFile(e.name);
		if (!Files.exists(f))
			return;
		try {
			JsonObject o = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
			e.description = o.has("description") ? o.get("description").getAsString() : "";
			e.verified = o.has("verified") && o.get("verified").getAsBoolean();
			e.source = o.has("source") ? o.get("source").getAsString() : e.source;
			e.author = o.has("author") ? o.get("author").getAsString() : "";
			e.rotate = o.has("rotate") ? o.get("rotate").getAsString() : "none";
			e.tags = new ArrayList<>();
			if (o.has("tags"))
				for (JsonElement t : o.getAsJsonArray("tags"))
					e.tags.add(t.getAsString());
			if (o.has("tests") && o.get("tests").isJsonArray())
				e.tests = new ArrayList<>(PlanParser.parseTests(o.getAsJsonArray("tests")));
		} catch (Exception ex) {
			AibuilderMod.LOGGER.warn("[AIBuilder] Bad metadata file {}", f, ex);
		}
	}

	public static void saveMeta(Entry e) throws IOException {
		JsonObject o = new JsonObject();
		o.addProperty("description", e.description);
		JsonArray tags = new JsonArray();
		e.tags.forEach(tags::add);
		o.add("tags", tags);
		o.addProperty("verified", e.verified);
		o.addProperty("source", e.source);
		o.addProperty("author", e.author);
		if (!"none".equals(e.rotate))
			o.addProperty("rotate", e.rotate);
		o.add("tests", PlanWriter.testsJson(e.tests));
		Files.createDirectories(dir());
		Files.writeString(metaFile(e.name), GSON.toJson(o), StandardCharsets.UTF_8);
	}

	/** Saves a design taught in-game as config/aibuilder/library/&lt;name&gt;.json (+ meta) and adds it to the library. */
	public static Entry saveCaptured(String rawName, Map<BlockPos, BlockState> blocks, List<BuildPlan.Test> tests, String description, String author) throws IOException {
		String name = normalize(rawName);
		Path file = dir().resolve(name + ".json");
		Files.createDirectories(dir());
		Files.writeString(file, PlanWriter.toJsonString(name, description, blocks, tests), StandardCharsets.UTF_8);
		Entry e = new Entry(name, file, false);
		e.description = description;
		e.tests = new ArrayList<>(tests);
		e.verified = !tests.isEmpty();
		e.source = "taught";
		e.author = author;
		e.tags = keywords(name + " " + description).stream().limit(8).toList();
		saveMeta(e);
		synchronized (BlueprintLibrary.class) {
			ENTRIES.put(name, e);
		}
		return e;
	}

	// ------------------------------------------------------------------ retrieval for the model

	private static final Set<String> STOP = new HashSet<>(Arrays.asList("a", "an", "the", "and", "or", "of", "to", "with", "for", "in", "on", "me", "my", "it", "that",
			"build", "make", "create", "please", "some", "small", "big", "simple", "basic", "using", "use", "is", "be", "which", "when", "can", "you"));

	public static List<String> keywords(String text) {
		List<String> out = new ArrayList<>();
		for (String w : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
			if (w.length() < 2 || STOP.contains(w))
				continue;
			if (w.endsWith("s") && w.length() > 3)
				w = w.substring(0, w.length() - 1); // crude plural stemming
			if (!out.contains(w))
				out.add(w);
		}
		return out;
	}

	/** Library entries ranked by keyword overlap with the prompt (verified designs first on ties). */
	public static List<Entry> search(String prompt, int limit) {
		List<String> q = keywords(prompt);
		if (q.isEmpty())
			return List.of();
		record Scored(Entry e, double score) {
		}
		List<Scored> scored = new ArrayList<>();
		for (Entry e : all()) {
			List<String> doc = keywords(e.name.replace('_', ' ') + " " + e.description + " " + String.join(" ", e.tags));
			double s = 0;
			for (String w : q)
				for (String d : doc)
					if (d.equals(w))
						s += 1.0;
					else if (d.length() > 3 && w.length() > 3 && (d.startsWith(w) || w.startsWith(d)))
						s += 0.5;
			if (s > 0)
				scored.add(new Scored(e, s + (e.verified ? 0.25 : 0)));
		}
		scored.sort(Comparator.comparingDouble((Scored x) -> -x.score()));
		return scored.stream().limit(limit).map(Scored::e).toList();
	}

	/**
	 * Text added to the build request: the catalogue of modules, the full plans of the most relevant small designs,
	 * and how to place a module. Empty when the library is empty.
	 */
	public static String promptSection(String prompt) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		if (ENTRIES.isEmpty() || cfg.libraryExamples <= 0)
			return "";
		StringBuilder sb = new StringBuilder("\n\n# Jen's blueprint library\n");
		sb.append("These designs exist and can be placed exactly as a module: {\"op\":\"module\",\"name\":\"NAME\",\"origin\":[x,y,z],\"rotate\":\"none|clockwise_90|180|counterclockwise_90\"}\n")
				.append("origin is where the module's minimum corner goes; rotation turns it around the vertical axis (its front faces south when rotate is none). ")
				.append("Its own tests are added automatically. Prefer [verified] modules for redstone logic instead of designing gates from scratch, and connect them with wire.\n");
		int listed = 0;
		for (Entry e : all()) {
			if (listed++ >= 60) {
				sb.append("- ... (more designs exist)\n");
				break;
			}
			sb.append("- ").append(e.summary()).append('\n');
		}
		int shown = 0;
		for (Entry e : search(prompt, 6)) {
			if (shown >= cfg.libraryExamples)
				break;
			try {
				BuildPlan p = e.plan();
				if (p.blocks.size() > cfg.libraryExampleMaxBlocks)
					continue;
				sb.append("\n## Reference design \"").append(e.name).append("\"").append(e.verified ? " (verified working)" : "").append('\n');
				List<BlockPos> inputs = e.inputs();
				if (!inputs.isEmpty())
					sb.append("Inputs: ").append(inputs.stream().map(PlanValidator::str).toList()).append('\n');
				sb.append(p.json.replaceAll("\\s*\\n\\s*", "")).append('\n');
				shown++;
			} catch (IOException ex) {
				// unreadable designs are just skipped
			}
		}
		return sb.toString();
	}
}
