package net.mcreator.aibuilder.builder.gen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.mcreator.aibuilder.builder.AIBuilderConfig;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Big builds from parts (task C, 6 Dec 2026). A build bigger than one generator part (32 blocks) gets a "layout" from a second
 * planner call (variant D of misc/eval/layout_eval.py): a template, its params, and only the parts that differ. Java owns all
 * geometry: {@link #resolve} turns template + part changes + anchors into placed boxes; the model never writes coordinates.
 * Frame: +x east, +z south, front = south, y = 0 ground. Coordinates are not normalised, so edits keep the same frame.
 */
public final class Layout {
	public static final int PART_SIZE = 32;
	public static final int MAX_PARTS = 12;
	/** Answer budget of layout calls: a 12-part layout is several hundred tokens, more than the default talkMaxTokens (400). */
	public static final int MAX_TOKENS = 1200;
	public static final List<String> TEMPLATES = List.of("castle", "winged_house", "village_row", "courtyard", "free");
	public static final List<String> PART_KINDS = List.of("house", "cabin", "cottage", "tower", "bridge", "barn", "shop", "church", "temple", "castle",
			"keep", "wall", "gate", "well", "pool", "fountain", "windmill", "lighthouse", "shelter", "garden", "path", "other");
	public static final List<String> SIDES = List.of("north", "south", "east", "west", "up");

	/** The layout prompt (as in the eval). */
	public static final String TEXT = """
			A build bigger than 32 blocks on a side is made of parts. Describe it with "layout":
			- template: castle, winged_house, village_row, courtyard or free. The template places its parts itself:
			  castle: keep, tower_nw, tower_ne, tower_sw, tower_se, wall_north, wall_east, wall_south, wall_west, gate (in the south wall)
			  winged_house: main (east-west), wing_east, wing_west (wings 2 = L shape, 3 = U shape open to the south)
			  village_row: path (east-west) and house_1 ... house_6 along it
			  courtyard: wall, gate (south), main (north side), well (centre), side_east, side_west
			  free: no template; list every part, the first one is the centre
			- params: size (small, medium, large), towers (0-4, castle), wings (2-3), houses (2-6), floors (1-4); leave out what doesn't apply
			- parts: only what differs from the template (for free: every part). Each part: {"id", and only the fields that change:
			  "kind", "size" (small/medium/large), "rotation" (0/90/180/270), "floors", "roof", "features",
			  "attach_to" (id) with "side" (north/south/east/west/up), or "near" (id), "remove": true to leave a template part out}.
			  New parts need a new id and attach_to or near. At most 12 parts in total. Never write coordinates.""";

	public static final String PROMPT = """
			You are Jen, a Minecraft builder. The player asked for a build that is too big for one part, so you plan
			how it is split into parts. Answer with JSON {"layout": ...} only.
			""" + TEXT;

	private static final Pattern BIG_WORDS = Pattern.compile("\\b(castle|fortress|fort|village|town|hamlet|manor|mansion|palace|courtyard|compound|farmstead|estate|"
			+ "l[- ]shaped|u[- ]shaped|row of|wings?)\\b", Pattern.CASE_INSENSITIVE);
	/** Kinds that stay one part even when the words mention a castle or village ("a castle gate", "a well in the village"). */
	private static final Set<String> SINGLE_KINDS = Set.of("well", "pool", "fountain", "gate", "wall", "garden", "bridge", "redstone", "statue");

	private Layout() {
	}

	/** Java decides "big": the spec's footprint is over one part, or the player's words name a multi-part build. */
	public static boolean isBig(String said, @Nullable JsonObject spec) {
		if (spec != null && spec.has("footprint") && spec.get("footprint").isJsonArray())
			for (JsonElement e : spec.getAsJsonArray("footprint"))
				if (e.isJsonPrimitive() && e.getAsInt() > PART_SIZE)
					return true;
		if (!BIG_WORDS.matcher(said).find())
			return false;
		// "a castle gate", "a well in the village" stay one part, but only when the player names that kind: the planner
		// sometimes calls a plain "build me a castle" a gate or "a village along a road" a wall (layout eval, 6 Dec 2026)
		String kind = spec == null ? "" : str(spec, "kind");
		if (!SINGLE_KINDS.contains(kind))
			return true;
		if (kind.equals("redstone") || kind.equals("statue"))
			return false;
		return !Pattern.compile("\\b" + kind + "s?\\b",Pattern.CASE_INSENSITIVE).matcher(said).find();
	}

	// ------------------------------------------------------------------ schema

	public static JsonObject schema() {
		JsonObject size = enumOf(List.of("small", "medium", "large"));
		JsonObject p = new JsonObject();
		p.add("id", type("string"));
		p.add("kind", enumOf(PART_KINDS));
		p.add("size", size);
		JsonObject rot = type("integer");
		JsonArray rv = new JsonArray();
		for (int r : new int[]{0, 90, 180, 270})
			rv.add(r);
		rot.add("enum", rv);
		p.add("rotation", rot);
		p.add("floors", range(1, 4));
		p.add("roof", enumOf(net.mcreator.aibuilder.builder.talk.PlannerSpec.ROOFS));
		JsonObject features = type("array");
		features.add("items", type("string"));
		p.add("features", features);
		p.add("attach_to", type("string"));
		p.add("side", enumOf(SIDES));
		p.add("near", type("string"));
		p.add("remove", type("boolean"));
		JsonObject part = object(p, List.of("id"));
		JsonObject params = new JsonObject();
		params.add("size", size.deepCopy());
		params.add("towers", range(0, 4));
		params.add("wings", range(2, 3));
		params.add("houses", range(2, 6));
		params.add("floors", range(1, 4));
		JsonObject parts = type("array");
		parts.addProperty("maxItems", MAX_PARTS);
		parts.add("items", part);
		JsonObject l = new JsonObject();
		l.add("template", enumOf(TEMPLATES));
		l.add("params", object(params, List.of()));
		l.add("parts", parts);
		return object(l, List.of("template", "params", "parts"));
	}

	/** Schema of the layout call's answer: {"layout": layout}. */
	public static JsonObject answerSchema() {
		JsonObject p = new JsonObject();
		p.add("layout", schema());
		return object(p, List.of("layout"));
	}

	// ------------------------------------------------------------------ resolved layout

	/** A placed part. Generated parts have a box (x, z, w, d at y); procedural parts (walls, paths) have runs instead. */
	public static final class Part {
		public final String id;
		public String kind, size, roof;
		public int rotation, floors;
		public List<String> features = new ArrayList<>();
		public boolean procedural;
		/** Box of a generated part in the build frame (w along x, d along z, after rotation). */
		public int x, y, z, w, d;
		/** Procedural runs: {x0, z0, x1, z1} footprints, filled from y = 0 to height - 1. */
		public final List<int[]> runs = new ArrayList<>();
		public int height, thickness;
		/** Attached to this part on this side (doorway between them), or placed near it. */
		public @Nullable String anchor, side;
		public boolean near;

		Part(String id, String kind) {
			this.id = id;
			this.kind = kind;
			this.size = "medium";
			this.roof = "";
			this.floors = 1;
		}

		public boolean gateLike() {
			return kind.equals("gate");
		}
	}

	/** Parts in merge order (first listed wins), arches to cut (gates through walls), and notes for the player. */
	public record Resolved(String template, List<Part> parts, List<int[]> arches, List<String> notes) {
	}

	/** Size class tables: footprint w x d by role and class. */
	private static int[] footprint(String role, String size) {
		int c = switch (size) {
			case "small" -> 0;
			case "large" -> 2;
			default -> 1;
		};
		return switch (role) {
			case "tower", "lighthouse", "windmill" -> new int[]{new int[]{5, 7, 9}[c], new int[]{5, 7, 9}[c]};
			case "keep", "castle" -> new int[]{new int[]{11, 15, 19}[c], new int[]{11, 15, 19}[c]};
			case "gate" -> new int[]{new int[]{7, 9, 11}[c], new int[]{5, 5, 7}[c]};
			case "well" -> new int[]{new int[]{5, 7, 9}[c], new int[]{5, 7, 9}[c]};
			case "pool" -> new int[]{new int[]{7, 9, 13}[c], new int[]{7, 9, 11}[c]};
			case "fountain" -> new int[]{new int[]{7, 7, 9}[c], new int[]{7, 7, 9}[c]};
			case "main_wing" -> new int[]{new int[]{17, 23, 29}[c], new int[]{7, 9, 11}[c]}; // two wings + a yard of 3/5/7 fit under it
			case "wing" -> new int[]{new int[]{7, 9, 11}[c], new int[]{9, 11, 15}[c]};
			case "row_house" -> new int[]{new int[]{7, 9, 11}[c], new int[]{7, 9, 11}[c]};
			case "court_main" -> new int[]{new int[]{9, 11, 15}[c], new int[]{7, 9, 9}[c]};
			default -> new int[]{new int[]{7, 11, 15}[c], new int[]{7, 9, 11}[c]};
		};
	}

	private static String defaultRoof(String kind) {
		return switch (kind) {
			case "tower", "lighthouse", "windmill" -> "pyramid";
			case "keep", "castle", "gate", "well" -> "flat";
			case "pool", "fountain" -> "none";
			default -> "gable";
		};
	}

	/** Template part with its role (for sizes) and defaults. */
	private record Slot(String id, String kind, String role, boolean present) {
	}

	/**
	 * Turns a planner layout into placed parts. {@code mainKind}: the spec's kind (village houses use it); {@code floors}: the
	 * spec's floors. Throws IllegalArgumentException with a reason the player can read when it can't be built.
	 */
	public static Resolved resolve(JsonObject layout, String mainKind, int specFloors) {
		String template = str(layout, "template");
		if (!TEMPLATES.contains(template))
			template = "free";
		JsonObject params = layout.has("params") && layout.get("params").isJsonObject() ? layout.getAsJsonObject("params") : new JsonObject();
		String size = List.of("small", "medium", "large").contains(str(params, "size")) ? str(params, "size") : "medium";
		int floors = clamp(intOf(params, "floors", Math.max(1, specFloors)), 1, 4);
		List<String> notes = new ArrayList<>();

		// template slots
		List<Slot> slots = new ArrayList<>();
		String houseKind = List.of("house", "cabin", "cottage", "shop", "barn", "church", "shelter").contains(mainKind) ? mainKind : "house";
		switch (template) {
			case "castle" -> {
				int towers = clamp(intOf(params, "towers", 4), 0, 4);
				List<String> order = List.of("tower_sw", "tower_se", "tower_nw", "tower_ne");
				slots.add(new Slot("keep", "keep", "keep", true));
				for (String t : List.of("tower_nw", "tower_ne", "tower_sw", "tower_se"))
					slots.add(new Slot(t, "tower", "tower", order.indexOf(t) < towers));
				slots.add(new Slot("gate", "gate", "gate", true));
				for (String w : List.of("wall_north", "wall_east", "wall_south", "wall_west"))
					slots.add(new Slot(w, "wall", "wall", true));
			}
			case "winged_house" -> {
				int wings = clamp(intOf(params, "wings", 3), 2, 3);
				slots.add(new Slot("main", houseKind, "main_wing", true));
				slots.add(new Slot("wing_east", houseKind, "wing", true));
				slots.add(new Slot("wing_west", houseKind, "wing", wings >= 3));
			}
			case "village_row" -> {
				int houses = clamp(intOf(params, "houses", 4), 2, 6);
				for (int i = 1; i <= 6; i++)
					slots.add(new Slot("house_" + i, houseKind, "row_house", i <= houses));
				slots.add(new Slot("path", "path", "path", true));
			}
			case "courtyard" -> {
				slots.add(new Slot("main", houseKind, "court_main", true));
				slots.add(new Slot("gate", "gate", "gate", true));
				slots.add(new Slot("well", "well", "well", true));
				slots.add(new Slot("side_east", "house", "house", false));
				slots.add(new Slot("side_west", "house", "house", false));
				slots.add(new Slot("wall", "wall", "wall", true));
			}
			default -> {
			}
		}

		// parts from the slots, then the planner's changes
		Map<String, Part> byId = new LinkedHashMap<>();
		Map<String, String> roleOf = new LinkedHashMap<>();
		for (Slot sl : slots)
			if (sl.present) {
				Part p = new Part(sl.id, sl.kind);
				p.size = sl.role.equals("keep") ? "large".equals(size) ? "large" : size : size;
				p.floors = sl.role.equals("tower") ? Math.max(floors, 2) : floors;
				p.roof = defaultRoof(sl.kind);
				byId.put(sl.id, p);
				roleOf.put(sl.id, sl.role);
			}
		List<Part> added = new ArrayList<>();
		JsonArray changes = layout.has("parts") && layout.get("parts").isJsonArray() ? layout.getAsJsonArray("parts") : new JsonArray();
		boolean first = true;
		for (JsonElement e : changes) {
			if (!e.isJsonObject())
				continue;
			JsonObject c = e.getAsJsonObject();
			String id = templateAlias(clean(str(c, "id")), c, slots, byId, added);
			if (id.isEmpty())
				continue;
			Slot slot = slots.stream().filter(s -> s.id.equals(id)).findFirst().orElse(null);
			if (c.has("remove") && c.get("remove").isJsonPrimitive() && c.get("remove").getAsBoolean()) {
				byId.remove(id);
				added.removeIf(a -> a.id.equals(id));
				continue;
			}
			Part p = byId.get(id);
			if (p == null)
				p = added.stream().filter(a -> a.id.equals(id)).findFirst().orElse(null);
			boolean isNew = p == null;
			if (isNew) {
				String kind = PART_KINDS.contains(str(c, "kind")) ? str(c, "kind") : slot != null ? slot.kind : "house";
				p = new Part(id, kind);
				p.size = size;
				p.floors = floors;
				p.roof = defaultRoof(kind);
				if (slot != null) {
					byId.put(id, p);
					roleOf.put(id, slot.role);
				} else {
					added.add(p);
					roleOf.put(id, kind);
				}
			}
			if (PART_KINDS.contains(str(c, "kind")))
				p.kind = str(c, "kind");
			if (List.of("small", "medium", "large").contains(str(c, "size")))
				p.size = str(c, "size");
			if (c.has("rotation") && c.get("rotation").isJsonPrimitive())
				p.rotation = Math.floorMod(c.get("rotation").getAsInt() / 90 * 90, 360);
			if (c.has("floors") && c.get("floors").isJsonPrimitive())
				p.floors = clamp(c.get("floors").getAsInt(), 1, 4);
			if (net.mcreator.aibuilder.builder.talk.PlannerSpec.ROOFS.contains(str(c, "roof")))
				p.roof = str(c, "roof");
			if (c.has("features") && c.get("features").isJsonArray()) {
				p.features.clear();
				for (JsonElement f : c.getAsJsonArray("features"))
					p.features.add(f.getAsString());
			}
			if (isNew && slot == null) {
				String to = clean(str(c, "attach_to")), side = str(c, "side"), near = clean(str(c, "near"));
				if (!to.isEmpty() && SIDES.contains(side)) {
					p.anchor = to;
					p.side = side;
				} else if (!to.isEmpty() || !near.isEmpty()) {
					p.anchor = !near.isEmpty() ? near : to; // attach without a side: put it near
					p.near = true;
				} else if (!(template.equals("free") && first)) {
					p.near = true; // no anchor: near the centre part
				}
			}
			first = false;
		}
		if (byId.size() + added.size() > MAX_PARTS)
			throw new IllegalArgumentException("that has " + (byId.size() + added.size()) + " parts; I can build at most " + MAX_PARTS + " at once");

		// geometry of the template parts
		List<Part> parts = new ArrayList<>();
		List<int[]> arches = new ArrayList<>();
		for (Map.Entry<String, Part> en : byId.entrySet())
			size(en.getValue(), roleOf.get(en.getKey()));
		switch (template) {
			case "castle" -> castle(byId, size, parts, arches);
			case "winged_house" -> winged(byId, parts);
			case "village_row" -> village(byId, parts);
			case "courtyard" -> courtyard(byId, size, parts, arches);
			default -> {
			}
		}
		// new parts by anchors, in list order; anchors to parts placed later are retried, cycles go near the centre
		for (Part p : added)
			size(p, roleOf.get(p.id));
		List<Part> todo = new ArrayList<>(added);
		if (template.equals("free") && !todo.isEmpty() && parts.isEmpty()) {
			Part c = todo.remove(0);
			c.anchor = null;
			c.side = null;
			c.near = false;
			parts.add(c);
		}
		for (int pass = 0; pass < 3 && !todo.isEmpty(); pass++)
			for (var it = todo.iterator(); it.hasNext(); ) {
				Part p = it.next();
				Part target = find(parts, p.anchor);
				if (target == null && pass < 2 && p.anchor != null && todo.stream().anyMatch(t -> t.id.equals(p.anchor)))
					continue; // its anchor comes later
				if (target == null) {
					if (parts.isEmpty())
						continue;
					target = parts.stream().filter(q -> !q.procedural).findFirst().orElse(parts.get(0));
					p.near = true;
				}
				if (place(p, target, parts))
					parts.add(p);
				else
					notes.add("I left out " + p.id.replace('_', ' ') + ": there was no free room next to " + target.id.replace('_', ' ') + ".");
				it.remove();
			}
		for (Part p : todo) {
			if (parts.isEmpty()) {
				parts.add(p);
				continue;
			}
			Part target = parts.stream().filter(q -> !q.procedural).findFirst().orElse(parts.get(0));
			p.anchor = target.id;
			p.side = null;
			p.near = true;
			if (place(p, target, parts))
				parts.add(p);
		}
		if (parts.stream().noneMatch(p -> !p.procedural))
			throw new IllegalArgumentException("the layout has no buildings left");

		// bounds
		int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE, maxY = 0;
		for (Part p : parts)
			for (int[] b : boxes(p)) {
				minX = Math.min(minX, b[0]);
				minZ = Math.min(minZ, b[1]);
				maxX = Math.max(maxX, b[2]);
				maxZ = Math.max(maxZ, b[3]);
			}
		for (Part p : parts)
			maxY = Math.max(maxY, p.procedural ? p.height : p.y + height(p));
		int limit = AIBuilderConfig.get().maxSize;
		if (maxX - minX + 1 > limit || maxZ - minZ + 1 > limit || maxY > limit)
			throw new IllegalArgumentException("that would be " + (maxX - minX + 1) + "x" + maxY + "x" + (maxZ - minZ + 1) + " blocks, over my limit of " + limit
					+ " per side; try size small or fewer parts");
		return new Resolved(template, parts, arches, notes);
	}

	/** Planned height of a generated part (clamped to the generator's grid). */
	public static int height(Part p) {
		return Math.min(PART_SIZE, GeneratedBuild.height(p.kind.equals("keep") ? "castle" : p.kind, p.w, p.d, p.floors, p.roof));
	}

	/** y of a part's wall top (floors of 4 blocks + floor layer): roofs start here. */
	public static int wallTop(Part p) {
		return p.y + p.floors * 4 + 1;
	}

	private static final Set<String> OWN_SIZE = Set.of("tower", "lighthouse", "windmill", "keep", "castle", "gate", "well", "pool", "fountain");

	/** Footprint from the part's role (template slot) and size class; towers, gates, wells... always use their own sizes. */
	private static void size(Part p, @Nullable String role) {
		if (p.kind.equals("wall") || p.kind.equals("path")) {
			p.procedural = true;
			return;
		}
		String r = "keep".equals(role) && p.kind.equals("keep") ? "keep" : OWN_SIZE.contains(p.kind) ? p.kind
				: role != null && List.of("main_wing", "wing", "row_house", "court_main").contains(role) ? role : "house";
		int[] f = footprint(r, p.size);
		boolean turned = p.rotation == 90 || p.rotation == 270;
		p.w = turned ? f[1] : f[0];
		p.d = turned ? f[0] : f[1];
	}

	// ------------------------------------------------------------------ templates

	private static void castle(Map<String, Part> byId, String size, List<Part> out, List<int[]> arches) {
		int c = size.equals("small") ? 0 : size.equals("large") ? 2 : 1;
		int L = new int[]{33, 45, 61}[c], H = new int[]{6, 7, 8}[c], T = 3;
		Part keep = byId.get("keep");
		if (keep != null) {
			keep.x = (L - keep.w) / 2;
			keep.z = Math.max(T + 2, (L - keep.d) / 2 - 2);
			out.add(keep);
		}
		for (String t : List.of("tower_nw", "tower_ne", "tower_sw", "tower_se")) {
			Part p = byId.get(t);
			if (p == null)
				continue;
			int off = (p.w - T) / 2; // tower centred on the wall corner
			p.x = t.endsWith("w") ? -off : L - p.w + off;
			p.z = t.contains("_n") ? -off : L - p.d + off;
			out.add(p);
		}
		Part gate = byId.get("gate");
		if (gate != null) {
			gate.x = (L - gate.w) / 2;
			gate.z = L - gate.d + 1; // sticks out one block in front of the wall
			out.add(gate);
			arches.add(new int[]{gate.x + gate.w / 2, Math.min(gate.z, L - T), gate.z + gate.d - 1, 3}); // {centre x, z0, z1, width}
		} else if (byId.containsKey("wall_south"))
			arches.add(new int[]{L / 2, L - T, L - 1, 3});
		int[][] runs = {{0, 0, L - 1, T - 1}, {L - T, 0, L - 1, L - 1}, {0, L - T, L - 1, L - 1}, {0, 0, T - 1, L - 1}};
		String[] ids = {"wall_north", "wall_east", "wall_south", "wall_west"};
		for (int i = 0; i < 4; i++) {
			Part w = byId.get(ids[i]);
			if (w == null)
				continue;
			w.runs.add(runs[i]);
			w.height = H;
			w.thickness = T;
			out.add(w);
		}
	}

	private static void winged(Map<String, Part> byId, List<Part> out) {
		Part main = byId.get("main");
		if (main == null)
			throw new IllegalArgumentException("a winged house needs its main wing");
		out.add(main);
		Part east = byId.get("wing_east"), west = byId.get("wing_west");
		if (east != null) {
			east.x = main.x + main.w - east.w;
			east.z = main.z + main.d - 1;
			east.anchor = "main";
			east.side = "south";
			out.add(east);
		}
		if (west != null) {
			west.x = main.x;
			west.z = main.z + main.d - 1;
			west.anchor = "main";
			west.side = "south";
			out.add(west);
		}
	}

	private static void village(Map<String, Part> byId, List<Part> out) {
		List<Part> houses = new ArrayList<>();
		for (int i = 1; i <= 6; i++)
			if (byId.get("house_" + i) != null)
				houses.add(byId.get("house_" + i));
		int north = Math.min(houses.size(), 3), h = 0;
		for (Part p : houses)
			h = Math.max(h, Math.max(p.w, p.d));
		int step = h + 3, len = 0;
		for (int i = 0; i < houses.size(); i++) {
			Part p = houses.get(i);
			boolean n = i < north;
			int slot = n ? i : i - north;
			if (!n && p.rotation == 0)
				p.rotation = 180; // the south side faces the path (180 keeps width and depth)
			p.x = slot * step + (h - p.w) / 2;
			p.z = n ? h - p.d : h + 3;
			len = Math.max(len, slot * step + h);
			out.add(p);
		}
		Part path = byId.get("path");
		if (path != null) {
			path.runs.add(new int[]{0, h, Math.max(len - 1, 2), h + 2});
			path.height = 1;
			out.add(path);
		}
	}

	private static void courtyard(Map<String, Part> byId, String size, List<Part> out, List<int[]> arches) {
		int c = size.equals("small") ? 0 : size.equals("large") ? 2 : 1;
		int L = new int[]{21, 27, 35}[c];
		Part main = byId.get("main");
		if (main != null) {
			main.x = (L - main.w) / 2;
			main.z = 0;
			out.add(main);
		}
		Part gate = byId.get("gate");
		if (gate != null) {
			gate.x = (L - gate.w) / 2;
			gate.z = L - gate.d;
			out.add(gate);
			arches.add(new int[]{gate.x + gate.w / 2, gate.z, L - 1, 3});
		}
		Part well = byId.get("well");
		if (well != null) {
			well.x = (L - well.w) / 2;
			well.z = (L - well.d) / 2 + 1;
			out.add(well);
		}
		Part east = byId.get("side_east"), west = byId.get("side_west");
		if (east != null) {
			if (east.rotation == 0)
				turn(east, 90); // door towards the yard (west)
			east.x = L - east.w;
			east.z = (L - east.d) / 2 + 1;
			out.add(east);
		}
		if (west != null) {
			if (west.rotation == 0)
				turn(west, 270);
			west.x = 0;
			west.z = (L - west.d) / 2 + 1;
			out.add(west);
		}
		Part wall = byId.get("wall");
		if (wall != null) {
			wall.runs.add(new int[]{0, 0, L - 1, 0});
			wall.runs.add(new int[]{0, L - 1, L - 1, L - 1});
			wall.runs.add(new int[]{0, 0, 0, L - 1});
			wall.runs.add(new int[]{L - 1, 0, L - 1, L - 1});
			wall.height = 4;
			wall.thickness = 1;
			out.add(wall);
			if (gate == null)
				arches.add(new int[]{L / 2, L - 1, L - 1, 3});
		}
	}

	private static void turn(Part p, int rotation) {
		p.rotation = rotation;
		if (rotation == 90 || rotation == 270) {
			int t = p.w;
			p.w = p.d;
			p.d = t;
		}
	}

	// ------------------------------------------------------------------ anchors

	/** Places {@code p} next to {@code t} (attach: flush, sharing one wall; near: 3 blocks away on the freest side). */
	private static boolean place(Part p, Part t, List<Part> placed) {
		int[] tb = bounds(t);
		int tx = tb[0], tz = tb[1], tw = tb[2] - tb[0] + 1, td = tb[3] - tb[1] + 1;
		if (p.procedural) {
			// a free-standing wall or path: a run along the target's south side
			p.runs.add(p.kind.equals("path") ? new int[]{tx, tz + td + 1, tx + tw - 1, tz + td + 3} : new int[]{tx - 2, tz + td + 2, tx + tw + 1, tz + td + 2});
			p.height = p.kind.equals("path") ? 1 : 4;
			p.thickness = 1;
			return true;
		}
		List<String> sides = !p.near && p.side != null ? List.of(p.side) : List.of("east", "west", "south", "north");
		for (String side : sides) {
			int gap = p.near ? 3 : -1; // attach: overlap one block (shared wall)
			int x = tx + (tw - p.w) / 2, z = tz + (td - p.d) / 2, y = 0;
			switch (side) {
				case "east" -> x = tx + tw + gap;
				case "west" -> x = tx - p.w - gap;
				case "south" -> z = tz + td + gap;
				case "north" -> z = tz - p.d - gap;
				default -> y = t.procedural ? t.height : wallTop(t); // up: on the target's wall top
			}
			for (int push = 0; push <= 3; push++) {
				p.x = x;
				p.z = z;
				p.y = y;
				if (!overlaps(p, placed, p.near ? null : t)) {
					if (!p.near)
						p.side = side;
					return true;
				}
				if (side.equals("up"))
					break;
				switch (side) {
					case "east" -> x += 2;
					case "west" -> x -= 2;
					case "south" -> z += 2;
					default -> z -= 2;
				}
			}
		}
		return false;
	}

	private static boolean overlaps(Part p, List<Part> placed, @Nullable Part target) {
		for (Part q : placed) {
			if (q.procedural)
				continue;
			int ax0 = p.x, ax1 = p.x + p.w - 1, az0 = p.z, az1 = p.z + p.d - 1;
			int bx0 = q.x, bx1 = q.x + q.w - 1, bz0 = q.z, bz1 = q.z + q.d - 1;
			int ox = Math.min(ax1, bx1) - Math.max(ax0, bx0) + 1, oz = Math.min(az1, bz1) - Math.max(az0, bz0) + 1;
			if (ox <= 0 || oz <= 0)
				continue;
			if (p.y >= q.y + height(q) || q.y >= p.y + height(p))
				continue; // stacked
			if (q == target && (ox == 1 || oz == 1))
				continue; // the shared wall of an attachment
			return true;
		}
		return false;
	}

	/** Footprint boxes {x0, z0, x1, z1} of a part. */
	public static List<int[]> boxes(Part p) {
		if (p.procedural)
			return p.runs;
		return List.of(new int[]{p.x, p.z, p.x + p.w - 1, p.z + p.d - 1});
	}

	private static int[] bounds(Part p) {
		int[] b = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
		for (int[] r : boxes(p)) {
			b[0] = Math.min(b[0], r[0]);
			b[1] = Math.min(b[1], r[1]);
			b[2] = Math.max(b[2], r[2]);
			b[3] = Math.max(b[3], r[3]);
		}
		if (b[0] == Integer.MAX_VALUE)
			return new int[]{0, 0, 0, 0};
		return b;
	}

	private static @Nullable Part find(List<Part> parts, @Nullable String id) {
		if (id == null)
			return null;
		for (Part p : parts)
			if (p.id.equals(id))
				return p;
		return null;
	}

	// ------------------------------------------------------------------ helpers

	/**
	 * The planner sometimes lists the template's parts again under new ids ("keep_base", "tower_nw_base") instead of the
	 * template ids, which would add a second keep and four more towers (layout eval, 6 Dec 2026). A new, unanchored id that
	 * starts with a template id is read as a change to that template part (the longest matching id wins).
	 */
	private static String templateAlias(String id, JsonObject c, List<Slot> slots, Map<String, Part> byId, List<Part> added) {
		if (id.isEmpty() || byId.containsKey(id) || added.stream().anyMatch(a -> a.id.equals(id)) || slots.stream().anyMatch(s -> s.id.equals(id)))
			return id;
		if (!str(c, "attach_to").isEmpty() || !str(c, "near").isEmpty())
			return id;
		String best = id;
		for (Slot s : slots)
			if (id.startsWith(s.id + "_") && s.id.length() > (best.equals(id) ? 0 : best.length()))
				best = s.id;
		return best;
	}

	private static String clean(String id) {
		String s = id.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
		return s.equals("none") || s.equals("null") || SIDES.contains(s) || s.equals("near") ? "" : s;
	}

	static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim().toLowerCase(Locale.ROOT) : "";
	}

	private static int intOf(JsonObject o, String k, int def) {
		try {
			return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : def;
		} catch (NumberFormatException e) {
			return def;
		}
	}

	private static int clamp(int v, int lo, int hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	private static JsonObject type(String t) {
		JsonObject o = new JsonObject();
		o.addProperty("type", t);
		return o;
	}

	private static JsonObject range(int lo, int hi) {
		JsonObject o = type("integer");
		o.addProperty("minimum", lo);
		o.addProperty("maximum", hi);
		return o;
	}

	private static JsonObject enumOf(List<String> values) {
		JsonObject o = type("string");
		JsonArray a = new JsonArray();
		values.forEach(a::add);
		o.add("enum", a);
		return o;
	}

	private static JsonObject object(JsonObject props, List<String> required) {
		JsonObject o = type("object");
		o.add("properties", props);
		JsonArray r = new JsonArray();
		required.forEach(r::add);
		o.add("required", r);
		o.addProperty("additionalProperties", false);
		return o;
	}

	/**
	 * Offline eval (misc/eval/layout_compare.py): resolves every layout in a layout_eval results file and writes one JSON line
	 * per record: id, seed, ok, error, and the placed parts (id, kind, floors, box or runs, anchor, side). Args: in, out.
	 */
	public static void writeResolveEval(java.nio.file.Path in, java.nio.file.Path out) throws java.io.IOException {
		List<String> lines = new ArrayList<>();
		for (String line : java.nio.file.Files.readAllLines(in, java.nio.charset.StandardCharsets.UTF_8)) {
			if (line.isBlank())
				continue;
			JsonObject rec = com.google.gson.JsonParser.parseString(line).getAsJsonObject();
			JsonObject o = new JsonObject();
			o.add("id", rec.get("id"));
			o.add("seed", rec.get("seed"));
			JsonObject layout = rec.has("layout") && rec.get("layout").isJsonObject() ? rec.getAsJsonObject("layout") : null;
			JsonObject spec = rec.has("spec") && rec.get("spec").isJsonObject() ? rec.getAsJsonObject("spec") : new JsonObject();
			if (layout == null) {
				o.addProperty("ok", false);
				o.addProperty("error", "no layout");
			} else {
				try {
					Resolved r = resolve(layout, str(spec, "kind"), intOf(spec, "floors", 1));
					o.addProperty("ok", true);
					o.addProperty("template", r.template());
					JsonArray parts = new JsonArray();
					for (Part p : r.parts()) {
						JsonObject j = new JsonObject();
						j.addProperty("id", p.id);
						j.addProperty("kind", p.kind);
						j.addProperty("floors", p.floors);
						j.addProperty("procedural", p.procedural);
						JsonArray box = new JsonArray();
						for (int v : new int[]{p.x, p.y, p.z, p.w, p.d})
							box.add(v);
						j.add("box", box);
						JsonArray runs = new JsonArray();
						for (int[] run : p.runs) {
							JsonArray a = new JsonArray();
							for (int v : run)
								a.add(v);
							runs.add(a);
						}
						j.add("runs", runs);
						if (p.anchor != null)
							j.addProperty("anchor", p.anchor);
						if (p.side != null)
							j.addProperty("side", p.side);
						parts.add(j);
					}
					o.add("parts", parts);
				} catch (IllegalArgumentException e) {
					o.addProperty("ok", false);
					o.addProperty("error", e.getMessage());
				}
			}
			lines.add(o.toString());
		}
		java.nio.file.Files.write(out, lines, java.nio.charset.StandardCharsets.UTF_8);
	}
}
