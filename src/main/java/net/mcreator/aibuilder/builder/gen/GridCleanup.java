package net.mcreator.aibuilder.builder.gen;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Clean-up pass for a generated build, run on shape names and orientation strings before they become blocks.
 * Plain Java with no Minecraft types, so it can be tested on its own (see misc/train/voxel/cleanup_test/).
 * <ol>
 * <li>Stairs and slabs that sit inside a wall become part of the wall; stairs that are not part of a roof, a staircase,
 * a trim line or an eave are removed (or filled in when they sit in a wall line). Open stairs (roofs, staircases,
 * door steps) are turned to climb toward the one side that rises next to them, or else to their roof row's facing.</li>
 * <li>Pieces not connected to the lowest layer are removed.</li>
 * <li>Beds, chests and workstations that touch outdoor air are removed (repeated, since removing one can open another).</li>
 * <li>Doors get both halves (the decoder drops a door whose upper cell is a wall block).</li>
 * <li>A build with an interior that cannot be walked into gets an entrance: a 2-tall door in a ground-storey wall, preferably
 * the south (front) side and away from corners, with the cells outside it cleared.</li>
 * <li>Beds, chests and workstations that touch outdoor air are removed (repeated, since removing one can open another).</li>
 * <li>A small furnisher puts a bed, a chest, a crafting table, a furnace and a lantern on indoor floor cells along a wall,
 * away from doors, for each that the build does not have yet.</li>
 * <li>Storeys (indoor layers split by a floor) that cannot be walked between get a ladder against a wall, through a hole in the
 * floor above, away from doors and furniture.</li>
 * </ol>
 * {@link #runWater()} replaces {@link #run} for pools and fountains: stairs and floating pieces as above, then {@link #fillBasins()}.
 * Indoors = a block somewhere above and a block somewhere along each of the four horizontal directions, which tolerates
 * the gaps the model leaves between wall tops and the roof.
 */
public final class GridCleanup {
	/** Furniture the furnisher makes sure of, in this order. */
	public static final List<String> DEFAULT_FURNITURE = List.of("bed", "chest", "crafting_table", "furnace", "lantern");

	private static final String[] DIRS = {"north", "south", "west", "east"};
	private static final int[][] DZX = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}}; // dz, dx per DIRS entry

	/** What the pass changed, for the log. */
	public static final class Stats {
		public int stairsToWall, stairsRemoved, stairsTurned, floating, furnitureRemoved, furniturePlaced, doorsFixed, entrance, ladders, water;

		@Override
		public String toString() {
			return "stairs to wall " + stairsToWall + ", stairs removed " + stairsRemoved + ", roof stairs turned " + stairsTurned + ", floating "
					+ floating + ", furniture removed " + furnitureRemoved + ", placed " + furniturePlaced + ", doors fixed " + doorsFixed
					+ ", entrance " + entrance + ", ladders " + ladders + ", water " + water;
		}
	}

	private final int sx, sy, sz;
	private final String[] shape, orient; // index (y * sz + z) * sx + x; shape names upper case (AIR, STAIRS, FULL...)
	private final Set<String> orients;
	private final Stats stats = new Stats();

	/**
	 * @param shape   shape name per cell, upper case, AIR for empty; changed in place
	 * @param orient  orientation string per cell ("" for none); changed in place
	 * @param orients every orientation string the generator knows: only these are written
	 */
	public GridCleanup(int sx, int sy, int sz, String[] shape, String[] orient, List<String> orients) {
		this.sx = sx;
		this.sy = sy;
		this.sz = sz;
		this.shape = shape;
		this.orient = orient;
		this.orients = new HashSet<>(orients);
	}

	public Stats run(List<String> furniture) {
		int[] ys = yRange();
		if (ys == null)
			return stats;
		stairs(ys[0], ys[1]);
		floating();
		doors();
		entrance();
		removeOutdoorFurniture();
		furnish(furniture);
		ladders();
		return stats;
	}

	/** For pools and fountains: no entrance, furniture or ladders; the largest basin is filled with water (or one is carved). */
	public Stats runWater() {
		return runWater(false);
	}

	/** For pools and fountains: when {@code fountain} is true, carving a basin leaves a central pillar. */
	public Stats runWater(boolean fountain) {
		int[] ys = yRange();
		if (ys == null)
			return stats;
		stairs(ys[0], ys[1]);
		floating();
		removeOutdoorFurniture();
		fillBasins(fountain);
		return stats;
	}

	// ------------------------------------------------------------------ helpers

	private int idx(int x, int y, int z) {
		return (y * sz + z) * sx + x;
	}

	private boolean in(int x, int y, int z) {
		return x >= 0 && y >= 0 && z >= 0 && x < sx && y < sy && z < sz;
	}

	private String at(int x, int y, int z) {
		return in(x, y, z) ? shape[idx(x, y, z)] : "AIR";
	}

	private boolean filled(int x, int y, int z) {
		return !at(x, y, z).equals("AIR");
	}

	private void set(int x, int y, int z, String s, String o) {
		shape[idx(x, y, z)] = s;
		orient[idx(x, y, z)] = o;
	}

	private static boolean stairOrSlab(String s) {
		return s.equals("STAIRS") || s.equals("SLAB");
	}

	private static boolean solid(String s) {
		return s.equals("FULL") || s.equals("PILLAR") || s.equals("LEAVES");
	}

	private static boolean wallish(String s) {
		return solid(s) || stairOrSlab(s) || s.equals("PANE");
	}

	private static boolean furniture(String s) {
		return s.equals("BED") || s.equals("CONTAINER") || s.equals("WORKSTATION");
	}

	private int[] yRange() {
		int lo = -1, hi = -1;
		for (int y = 0; y < sy; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++)
					if (filled(x, y, z)) {
						if (lo < 0)
							lo = y;
						hi = y;
					}
		return lo < 0 ? null : new int[]{lo, hi};
	}

	// ------------------------------------------------------------------ 1. stairs

	private void stairs(int y0, int y1) {
		List<int[]> cells = new ArrayList<>();
		for (int y = 0; y < sy; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++)
					if (stairOrSlab(at(x, y, z)))
						cells.add(new int[]{x, y, z});
		for (int[] c : cells) {
			int x = c[0], y = c[1], z = c[2];
			String s = at(x, y, z), o = orient[idx(x, y, z)];
			boolean covered = filled(x, y + 1, z);
			boolean line = (wallish(at(x, y, z - 1)) && wallish(at(x, y, z + 1))) || (wallish(at(x - 1, y, z)) && wallish(at(x + 1, y, z)));
			if (covered && line && y < y0 + (y1 - y0) * 0.75) { // inside a wall: make it part of the wall
				set(x, y, z, "FULL", "");
				stats.stairsToWall++;
				continue;
			}
			if (!s.equals("STAIRS"))
				continue;
			int run = 0;
			boolean step = false, sideSolid = false;
			for (int[] d : DZX) {
				if (stairOrSlab(at(x + d[1], y, z + d[0])))
					run++;
				if (stairOrSlab(at(x + d[1], y + 1, z + d[0])) || stairOrSlab(at(x + d[1], y - 1, z + d[0])))
					step = true;
				if (solid(at(x + d[1], y, z + d[0])))
					sideSolid = true;
			}
			boolean roof = !covered && y >= y0 + (y1 - y0) * 0.4;
			boolean eave = covered && o.contains("half=top") && sideSolid;
			if ((roof && (run > 0 || step)) || (!covered && (step || run >= 2)) || eave) {
				if (!covered && !o.contains("half=top"))
					turnRoofStair(x, y, z, o);
				continue;
			}
			if (line) {
				set(x, y, z, "FULL", "");
				stats.stairsToWall++;
			} else {
				set(x, y, z, "AIR", "");
				stats.stairsRemoved++;
			}
		}
	}

	/**
	 * An open stair (roof, staircase, door step) climbs toward the one side where something continues one block higher.
	 * When no single side does, it takes the facing most of its stair neighbours in the same layer share (a roof row).
	 */
	private void turnRoofStair(int x, int y, int z, String o) {
		String up = null;
		int n = 0;
		for (int i = 0; i < 4; i++) {
			int dz = DZX[i][0], dx = DZX[i][1];
			if (filled(x + dx, y + 1, z + dz)) {
				up = DIRS[i];
				n++;
			}
		}
		if (n != 1) {
			up = rowFacing(x, y, z);
			if (up == null)
				return;
		}
		String want = "facing=" + up + ",half=bottom";
		if (orients.contains(want) && !want.equals(o)) {
			orient[idx(x, y, z)] = want;
			stats.stairsTurned++;
		}
	}

	/** The facing at least two of the stair's same-layer stair neighbours share, or null. */
	private String rowFacing(int x, int y, int z) {
		Map<String, Integer> votes = new LinkedHashMap<>();
		for (int[] d : DZX) {
			int xx = x + d[1], zz = z + d[0];
			if (!at(xx, y, zz).equals("STAIRS"))
				continue;
			String o = orient[idx(xx, y, zz)];
			if (o.contains("half=top"))
				continue;
			for (String dir : DIRS)
				if (o.contains("facing=" + dir))
					votes.merge(dir, 1, Integer::sum);
		}
		for (Map.Entry<String, Integer> e : votes.entrySet())
			if (e.getValue() >= 2)
				return e.getKey();
		return null;
	}

	// ------------------------------------------------------------------ 2. floating pieces

	private void floating() {
		int[] ys = yRange();
		if (ys == null)
			return;
		boolean[] seen = new boolean[shape.length];
		ArrayDeque<int[]> q = new ArrayDeque<>();
		for (int z = 0; z < sz; z++)
			for (int x = 0; x < sx; x++)
				if (filled(x, ys[0], z)) {
					seen[idx(x, ys[0], z)] = true;
					q.add(new int[]{x, ys[0], z});
				}
		while (!q.isEmpty()) {
			int[] p = q.poll();
			for (int dy = -1; dy <= 1; dy++)
				for (int dz = -1; dz <= 1; dz++)
					for (int dx = -1; dx <= 1; dx++) {
						int x = p[0] + dx, y = p[1] + dy, z = p[2] + dz;
						if (in(x, y, z) && !seen[idx(x, y, z)] && filled(x, y, z)) {
							seen[idx(x, y, z)] = true;
							q.add(new int[]{x, y, z});
						}
					}
		}
		for (int i = 0; i < shape.length; i++)
			if (!seen[i] && !shape[i].equals("AIR")) {
				shape[i] = "AIR";
				orient[i] = "";
				stats.floating++;
			}
	}

	// ------------------------------------------------------------------ 3. + 4. furniture

	/** true for air that is indoors (see the class comment). */
	boolean[] indoors() {
		boolean[] r = new boolean[shape.length];
		for (int y = 0; y < sy; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++) {
					if (filled(x, y, z))
						continue;
					boolean ok = false;
					for (int yy = y + 1; yy < sy && !ok; yy++)
						ok = filled(x, yy, z);
					for (int[] d : DZX) {
						if (!ok)
							break;
						boolean hit = false;
						for (int k = 1; !hit && in(x + d[1] * k, y, z + d[0] * k); k++)
							hit = filled(x + d[1] * k, y, z + d[0] * k);
						ok = hit;
					}
					r[idx(x, y, z)] = ok;
				}
		return r;
	}

	private boolean touchesOutdoors(boolean[] inside, int x, int y, int z) {
		int[][] n = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
		for (int[] d : n) {
			int xx = x + d[0], yy = y + d[1], zz = z + d[2];
			if (!in(xx, yy, zz)) {
				if (yy >= 0) // past the sides or the top of the box: outdoors; below it: ground
					return true;
				continue;
			}
			if (!filled(xx, yy, zz) && !inside[idx(xx, yy, zz)])
				return true;
		}
		return false;
	}

	private void removeOutdoorFurniture() {
		boolean changed = true;
		while (changed) {
			changed = false;
			boolean[] inside = indoors();
			for (int y = 0; y < sy; y++)
				for (int z = 0; z < sz; z++)
					for (int x = 0; x < sx; x++)
						if (furniture(at(x, y, z)) && touchesOutdoors(inside, x, y, z)) {
							set(x, y, z, "AIR", "");
							stats.furnitureRemoved++;
							changed = true;
						}
		}
	}

	private boolean has(String s, String orientPart, boolean want) {
		for (int i = 0; i < shape.length; i++)
			if (shape[i].equals(s) && (orientPart == null || orient[i].contains(orientPart) == want))
				return true;
		return false;
	}

	private void furnish(List<String> furniture) {
		boolean[] inside = indoors();
		// floor cells: indoor air on a floor (or the ground), free above, next to a wall, not next to a door
		List<int[]> cells = new ArrayList<>(); // x, y, z, wall direction index
		for (int y = 0; y < sy; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++) {
					if (!inside[idx(x, y, z)] || filled(x, y + 1, z))
						continue;
					if (y > 0 && !(solid(at(x, y - 1, z)) || at(x, y - 1, z).equals("SLAB")))
						continue;
					boolean door = false;
					for (int dz = -1; dz <= 1; dz++)
						for (int dx = -1; dx <= 1; dx++)
							door |= at(x + dx, y, z + dz).equals("DOOR");
					if (door)
						continue;
					for (int i = 0; i < 4; i++)
						if (solid(at(x + DZX[i][1], y, z + DZX[i][0]))) {
							cells.add(new int[]{x, y, z, i});
							break;
						}
				}
		Map<String, Boolean> have = new LinkedHashMap<>();
		have.put("bed", has("BED", null, true));
		have.put("chest", has("CONTAINER", null, true));
		have.put("crafting_table", has("WORKSTATION", "facing=", false));
		have.put("furnace", has("WORKSTATION", "facing=", true));
		boolean light = false;
		for (int i = 0; i < shape.length; i++)
			light |= (shape[i].equals("LANTERN") || shape[i].equals("TORCH")) && isIndoorAdjacent(inside, i);
		have.put("lantern", light);
		Set<Integer> used = new HashSet<>();
		for (String f : furniture) {
			if (Boolean.TRUE.equals(have.get(f)))
				continue;
			for (int[] c : cells) {
				int x = c[0], y = c[1], z = c[2], wall = c[3];
				if (used.contains(idx(x, y, z)) || filled(x, y, z))
					continue;
				int away = wall ^ 1; // north<->south, west<->east
				if (f.equals("bed")) {
					// head against the wall here, foot one step into the room; the parser adds the head from the foot
					int fx = x + DZX[away][1], fz = z + DZX[away][0];
					if (!in(fx, y, fz) || !inside[idx(fx, y, fz)] || used.contains(idx(fx, y, fz)) || filled(fx, y, fz) || filled(fx, y + 1, fz))
						continue;
					if (y > 0 && !filled(fx, y - 1, fz))
						continue;
					String foot = "facing=" + DIRS[wall] + ",part=foot", head = "facing=" + DIRS[wall] + ",part=head";
					if (!orients.contains(foot) || !orients.contains(head))
						break;
					set(fx, y, fz, "BED", foot);
					set(x, y, z, "BED", head);
					used.add(idx(fx, y, fz));
				} else if (f.equals("lantern")) {
					set(x, y, z, "LANTERN", orients.contains("hanging=false") ? "hanging=false" : "");
				} else if (f.equals("chest") || f.equals("furnace")) {
					String o = "facing=" + DIRS[away];
					if (!orients.contains(o))
						break;
					set(x, y, z, f.equals("chest") ? "CONTAINER" : "WORKSTATION", o);
				} else {
					set(x, y, z, "WORKSTATION", "");
				}
				used.add(idx(x, y, z));
				stats.furniturePlaced++;
				break;
			}
		}
	}

	private boolean isIndoorAdjacent(boolean[] inside, int i) {
		int x = i % sx, z = (i / sx) % sz, y = i / (sx * sz);
		for (int[] d : new int[][]{{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}}) {
			int xx = x + d[0], yy = y + d[1], zz = z + d[2];
			if (in(xx, yy, zz) && inside[idx(xx, yy, zz)])
				return true;
		}
		return false;
	}

	// ------------------------------------------------------------------ 5. doors and the entrance

	/** Shapes a player walks through. */
	private static final Set<String> PASSABLE = Set.of("AIR", "DOOR", "LADDER", "CARPET", "TORCH", "PLANT", "SIGN", "BANNER", "REDSTONE", "SNOW_LAYER",
			"TRAPDOOR");

	private String orientFirst(String... options) {
		for (String o : options)
			if (orients.contains(o))
				return o;
		return "";
	}

	private static String prop(String o, String key, String fallback) {
		for (String kv : o.split(","))
			if (kv.startsWith(key + "="))
				return kv.substring(key.length() + 1);
		return fallback;
	}

	/** Every door is a lower half with an upper half above it (a wall block there becomes the upper half); a door in the top layer goes. */
	private void doors() {
		for (int z = 0; z < sz; z++)
			for (int x = 0; x < sx; x++)
				for (int y = 0; y < sy; y++) {
					if (!at(x, y, z).equals("DOOR"))
						continue;
					String o = orient[idx(x, y, z)];
					if (y + 1 >= sy) {
						set(x, y, z, "AIR", "");
						stats.doorsFixed++;
						continue;
					}
					String f = prop(o, "facing", "south"), h = prop(o, "hinge", "left");
					String lower = orientFirst("facing=" + f + ",half=lower,hinge=" + h, "facing=" + f + ",half=lower", "half=lower");
					String upper = orientFirst("facing=" + f + ",half=upper,hinge=" + h, "facing=" + f + ",half=upper", "half=upper");
					if (!o.equals(lower) || !at(x, y + 1, z).equals("DOOR") || !orient[idx(x, y + 1, z)].equals(upper))
						stats.doorsFixed++;
					set(x, y, z, "DOOR", lower);
					set(x, y + 1, z, "DOOR", upper);
					y++; // the upper half is done
				}
	}

	private boolean pass(int x, int y, int z) {
		if (y < 0)
			return false;
		if (!in(x, y, z))
			return true; // outside the box: open air
		return PASSABLE.contains(at(x, y, z));
	}

	/** A cell a player can stand in: two passable cells and something solid below (the ground below the box), or on a ladder. */
	private boolean stand(int x, int y, int z) {
		if (!in(x, y, z))
			return false;
		if (!pass(x, y, z) || !pass(x, y + 1, z))
			return false;
		return y == 0 || at(x, y, z).equals("LADDER") || at(x, y - 1, z).equals("LADDER") || !pass(x, y - 1, z);
	}

	/** Cells reachable on foot from the seeds: steps of one block up or down, ladders up and down. */
	private boolean[] walk(List<int[]> seeds) {
		boolean[] seen = new boolean[shape.length];
		ArrayDeque<int[]> q = new ArrayDeque<>();
		for (int[] p : seeds)
			if (!seen[idx(p[0], p[1], p[2])]) {
				seen[idx(p[0], p[1], p[2])] = true;
				q.add(p);
			}
		while (!q.isEmpty()) {
			int[] p = q.poll();
			int x = p[0], y = p[1], z = p[2];
			List<int[]> next = new ArrayList<>();
			for (int[] d : DZX)
				for (int dy = -1; dy <= 1; dy++)
					if (dy <= 0 || pass(x, y + 2, z))
						next.add(new int[]{x + d[1], y + dy, z + d[0]});
			if (at(x, y, z).equals("LADDER"))
				next.add(new int[]{x, y + 1, z});
			if (at(x, y - 1, z).equals("LADDER"))
				next.add(new int[]{x, y - 1, z});
			for (int[] n : next)
				if (stand(n[0], n[1], n[2]) && !seen[idx(n[0], n[1], n[2])]) {
					seen[idx(n[0], n[1], n[2])] = true;
					q.add(n);
				}
		}
		return seen;
	}

	/** Lowest filled layer, for the outdoor walk's starting cells. */
	private int lowestFilled() {
		int[] ys = yRange();
		return ys == null ? 0 : ys[0];
	}

	/** True if a walk that starts outside the build (cells on the box edge near the ground) reaches indoor air. */
	boolean enterable(boolean[] inside) {
		List<int[]> seeds = new ArrayList<>();
		int y0 = lowestFilled();
		for (int z = 0; z < sz; z++)
			for (int x = 0; x < sx; x++)
				if (x == 0 || z == 0 || x == sx - 1 || z == sz - 1)
					for (int y = 0; y <= Math.min(sy - 1, y0 + 1); y++)
						if (stand(x, y, z) && !inside[idx(x, y, z)])
							seeds.add(new int[]{x, y, z});
		boolean[] seen = walk(seeds);
		for (int i = 0; i < shape.length; i++)
			if (seen[i] && inside[i])
				return true;
		return false;
	}

	private int insideCount(boolean[] inside) {
		int n = 0;
		for (boolean b : inside)
			if (b)
				n++;
		return n;
	}

	/** Best wall cell for a door in layer yF, as (cell index << 2 | outward side), or -1. */
	private int doorCell(boolean[] inside, int yF) {
		int best = -1;
		double bestScore = Double.NEGATIVE_INFINITY;
		for (int z = 0; z < sz; z++)
			for (int x = 0; x < sx; x++)
				for (int i = 0; i < 4; i++) { // i = the outward side
					int dz = DZX[i][0], dx = DZX[i][1];
					String w = at(x, yF, z);
					if (w.equals("AIR") || w.equals("DOOR") || w.equals("LADDER") || furniture(w))
						continue;
					if (furniture(at(x, yF + 1, z)) || at(x, yF + 1, z).equals("LADDER"))
						continue;
					int ix = x - dx, iz = z - dz, ox = x + dx, oz = z + dz;
					if (!in(ix, yF, iz) || !inside[idx(ix, yF, iz)] || !at(ix, yF, iz).equals("AIR") || !pass(ix, yF + 1, iz))
						continue;
					if (yF > 0 && (!filled(x, yF - 1, z) || !filled(ix, yF - 1, iz)))
						continue;
					if (in(ox, yF, oz) && inside[idx(ox, yF, oz)])
						continue;
					// not at a corner: the wall goes on at both sides
					int pxd = DZX[i ^ 2][1], pzd = DZX[i ^ 2][0];
					if (!filled(x + pxd, yF, z + pzd) || !filled(x - pxd, yF, z - pzd))
						continue;
					double faceLen = (i < 2) ? sx : sz, mid = (i < 2) ? Math.abs(x - (sx - 1) / 2.0) : Math.abs(z - (sz - 1) / 2.0);
					double score = (DIRS[i].equals("south") ? 3 : 0) + 0.1 * faceLen - 0.3 * mid;
					if (score > bestScore) {
						bestScore = score;
						best = (idx(x, yF, z) << 2) | i;
					}
				}
		return best;
	}

	/** A 2-tall door in a ground-storey wall when the build has an interior nobody can walk into. */
	private void entrance() {
		boolean[] inside = indoors();
		if (insideCount(inside) < 4 || enterable(inside))
			return;
		// the lowest layers with indoor air, bottom up: the first with a usable wall cell gets the door
		int[] cnt = new int[sy];
		for (int c = 0; c < shape.length; c++)
			if (inside[c])
				cnt[c / (sx * sz)]++;
		int best = -1, yF = -1, tried = 0;
		for (int y = 0; y + 1 < sy && best < 0 && tried < 3; y++) {
			if (cnt[y] < 2)
				continue;
			tried++;
			best = doorCell(inside, y);
			yF = y;
		}
		if (best < 0)
			return;
		int i = best & 3, cell = best >> 2;
		int x = cell % sx, z = (cell / sx) % sz;
		String f = DIRS[i];
		set(x, yF, z, "DOOR", orientFirst("facing=" + f + ",half=lower,hinge=left", "facing=" + f + ",half=lower", "half=lower"));
		set(x, yF + 1, z, "DOOR", orientFirst("facing=" + f + ",half=upper,hinge=left", "facing=" + f + ",half=upper", "half=upper"));
		int ox = x + DZX[i][1], oz = z + DZX[i][0];
		for (int y = yF; y <= yF + 1; y++)
			if (in(ox, y, oz) && filled(ox, y, oz))
				set(ox, y, oz, "AIR", "");
		// a door on a raised floor gets steps down to the ground outside (stairs climbing toward the door)
		String up = orientFirst("facing=" + DIRS[i ^ 1] + ",half=bottom");
		for (int k = 1; k <= yF; k++) {
			int px = x + DZX[i][1] * k, pz = z + DZX[i][0] * k, py = yF - k;
			if (!in(px, py, pz) || (k == 1 && filled(px, py, pz)))
				break; // outside the box, or the door already has something to stand on
			if (filled(px, py, pz) && !at(px, py, pz).equals("STAIRS"))
				break; // reached higher ground
			set(px, py, pz, "STAIRS", up);
			for (int h = py + 1; h <= py + 2; h++)
				if (in(px, h, pz) && filled(px, h, pz))
					set(px, h, pz, "AIR", "");
		}
		stats.entrance++;
	}

	// ------------------------------------------------------------------ 6. storeys and ladders

	/** Storeys as {first y, last y}: runs of at least 2 layers with plenty of indoor air, split by floor layers. */
	List<int[]> storeys(boolean[] inside) {
		int[] cnt = new int[sy];
		int max = 0;
		for (int i = 0; i < shape.length; i++)
			if (inside[i])
				cnt[i / (sx * sz)]++;
		for (int c : cnt)
			max = Math.max(max, c);
		int thr = Math.max(4, max / 4);
		List<int[]> out = new ArrayList<>();
		int start = -1;
		for (int y = 0; y <= sy; y++) {
			boolean on = y < sy && cnt[y] >= thr;
			if (on && start < 0)
				start = y;
			if (!on && start >= 0) {
				if (y - start >= 2)
					out.add(new int[]{start, y - 1});
				start = -1;
			}
		}
		return out;
	}

	/** True if a walk from the lower storey's floor reaches indoor air of the upper storey. */
	boolean connected(boolean[] inside, int[] lower, int[] upper) {
		List<int[]> seeds = new ArrayList<>();
		for (int y = lower[0]; y <= lower[1]; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++)
					if (inside[idx(x, y, z)] && stand(x, y, z))
						seeds.add(new int[]{x, y, z});
		boolean[] seen = walk(seeds);
		for (int i = 0; i < shape.length; i++)
			if (seen[i] && inside[i] && i / (sx * sz) >= upper[0])
				return true;
		return false;
	}

	private boolean nearBusy(int x, int y, int z) {
		for (int dz = -1; dz <= 1; dz++)
			for (int dx = -1; dx <= 1; dx++) {
				String s = at(x + dx, y, z + dz);
				if (s.equals("DOOR") || s.equals("BED") || furniture(s) || s.equals("LANTERN"))
					return true;
			}
		return false;
	}

	/** A ladder between each pair of adjacent storeys that cannot be walked between. */
	private void ladders() {
		boolean[] inside = indoors();
		List<int[]> st = storeys(inside);
		List<int[]> doorCells = new ArrayList<>();
		for (int i = 0; i < shape.length; i++)
			if (shape[i].equals("DOOR"))
				doorCells.add(new int[]{i % sx, (i / sx) % sz});
		for (int k = 0; k + 1 < st.size(); k++) {
			int[] a = st.get(k), b = st.get(k + 1);
			if (connected(inside, a, b))
				continue;
			int best = -1;
			double bestScore = Double.NEGATIVE_INFINITY;
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++)
					for (int i = 0; i < 4; i++) { // i = the side the wall is on
						int wx = x + DZX[i][1], wz = z + DZX[i][0];
						boolean ok = (a[0] == 0 || filled(x, a[0] - 1, z));
						for (int y = a[0]; ok && y <= a[1]; y++)
							ok = at(x, y, z).equals("AIR") && inside[idx(x, y, z)];
						for (int y = a[1] + 1; ok && y < b[0]; y++) {
							String s = at(x, y, z);
							ok = s.equals("AIR") || solid(s) || s.equals("SLAB") || s.equals("CARPET");
						}
						ok = ok && b[0] + 1 < sy && at(x, b[0], z).equals("AIR") && at(x, b[0] + 1, z).equals("AIR") && inside[idx(x, b[0], z)];
						for (int y = a[0]; ok && y < b[0]; y++)
							ok = solid(at(wx, y, wz));
						ok = ok && !nearBusy(x, a[0], z) && !nearBusy(x, a[0] + 1, z) && !nearBusy(x, b[0], z);
						if (!ok)
							continue;
						int walls = 0;
						for (int[] d : DZX)
							if (solid(at(x + d[1], a[0], z + d[0])))
								walls++;
						double dist = Double.MAX_VALUE;
						for (int[] dc : doorCells)
							dist = Math.min(dist, Math.abs(dc[0] - x) + Math.abs(dc[1] - z));
						double score = (walls >= 2 ? 3 : 0) + (doorCells.isEmpty() ? 0 : 0.2 * Math.min(dist, 20));
						if (score > bestScore) {
							bestScore = score;
							best = (idx(x, 0, z) << 2) | i;
						}
					}
			if (best < 0)
				continue;
			int i = best & 3, cell = best >> 2;
			int x = cell % sx, z = (cell / sx) % sz;
			String o = orientFirst("facing=" + DIRS[i ^ 1]); // faces away from the wall it hangs on
			for (int y = a[0]; y < b[0]; y++)
				set(x, y, z, "LADDER", o);
			stats.ladders++;
			inside = indoors();
		}
	}

	// ------------------------------------------------------------------ 7. water (pools, fountains)

	/**
	 * Fills the largest basin (air enclosed by blocks in its layer, a floor or the ground below, at least half of it not under a full
	 * block) with LIQUID and opens its slab/stair lid. Without such a basin, one is carved into the top deck ({@link #carve}). The rim and
	 * the floor under the water become full blocks where they are not, so the water stays put. Returns cells filled.
	 */
	public int fillBasins() {
		return fillBasins(false);
	}

	public int fillBasins(boolean fountain) {
		String[] before = shape.clone();
		for (int y = 0; y < sy; y++) {
			// air in this layer that a flood from the box edge cannot reach is enclosed
			boolean[] leak = new boolean[sx * sz];
			ArrayDeque<int[]> q = new ArrayDeque<>();
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++)
					if ((x == 0 || z == 0 || x == sx - 1 || z == sz - 1) && at(x, y, z).equals("AIR")) {
						leak[z * sx + x] = true;
						q.add(new int[]{x, z});
					}
			while (!q.isEmpty()) {
				int[] p = q.poll();
				for (int[] d : DZX) {
					int x = p[0] + d[1], z = p[1] + d[0];
					if (x >= 0 && z >= 0 && x < sx && z < sz && !leak[z * sx + x] && at(x, y, z).equals("AIR")) {
						leak[z * sx + x] = true;
						q.add(new int[]{x, z});
					}
				}
			}
			// enclosed regions: fill a region only if every cell has a floor (block or water) below and at least half see the sky
			boolean[] done = new boolean[sx * sz];
			for (int z0 = 0; z0 < sz; z0++)
				for (int x0 = 0; x0 < sx; x0++) {
					if (done[z0 * sx + x0] || leak[z0 * sx + x0] || !at(x0, y, z0).equals("AIR"))
						continue;
					List<int[]> region = new ArrayList<>();
					ArrayDeque<int[]> r = new ArrayDeque<>();
					r.add(new int[]{x0, z0});
					done[z0 * sx + x0] = true;
					while (!r.isEmpty()) {
						int[] p = r.poll();
						region.add(p);
						for (int[] d : DZX) {
							int x = p[0] + d[1], z = p[1] + d[0];
							if (x >= 0 && z >= 0 && x < sx && z < sz && !done[z * sx + x] && !leak[z * sx + x] && at(x, y, z).equals("AIR")) {
								done[z * sx + x] = true;
								r.add(new int[]{x, z});
							}
						}
					}
					int floor = 0, sky = 0;
					for (int[] p : region) {
						if (y == 0 || (filled(p[0], y - 1, p[1]) && !PASSABLE.contains(at(p[0], y - 1, p[1]))))
							floor++;
						boolean open = true; // nothing above, or only a lid of slabs/stairs
						for (int yy = y + 1; yy < sy && open; yy++)
							open = !solid(at(p[0], yy, p[1]));
						if (open)
							sky++;
					}
					if (floor == region.size() && 2 * sky >= region.size())
						for (int[] p : region)
							set(p[0], y, p[1], "LIQUID", "");
				}
		}
		// keep the largest connected body of new water
		boolean[] seen = new boolean[shape.length];
		List<Integer> bestBody = List.of();
		for (int i = 0; i < shape.length; i++) {
			if (seen[i] || !shape[i].equals("LIQUID") || before[i].equals("LIQUID"))
				continue;
			List<Integer> body = new ArrayList<>();
			ArrayDeque<Integer> q = new ArrayDeque<>();
			q.add(i);
			seen[i] = true;
			while (!q.isEmpty()) {
				int c = q.poll();
				body.add(c);
				int x = c % sx, z = (c / sx) % sz, y = c / (sx * sz);
				int[][] n = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
				for (int[] d : n) {
					int xx = x + d[0], yy = y + d[1], zz = z + d[2];
					if (in(xx, yy, zz) && !seen[idx(xx, yy, zz)] && shape[idx(xx, yy, zz)].equals("LIQUID") && !before[idx(xx, yy, zz)].equals("LIQUID")) {
						seen[idx(xx, yy, zz)] = true;
						q.add(idx(xx, yy, zz));
					}
				}
			}
			if (body.size() > bestBody.size())
				bestBody = body;
		}
		Set<Integer> keep = new HashSet<>(bestBody);
		for (int i = 0; i < shape.length; i++)
			if (shape[i].equals("LIQUID") && !before[i].equals("LIQUID") && !keep.contains(i)) {
				shape[i] = "AIR";
				orient[i] = "";
			}
		int existing = 0;
		for (String s : before)
			if (s.equals("LIQUID"))
				existing++;
		int n = keep.size() >= 2 ? keep.size() : existing >= 2 ? 0 : carve(fountain);
		if (n > 0 || existing > 0)
			holdWater();
		stats.water += n;
		return n;
	}

	/**
	 * Carves a pool into the build's deck: the highest layer that covers at least half of the footprint, inside a 1-block rim,
	 * 2 deep where the layer below is filled too (the floor stays). Everything above the water is cleared. For fountains with
	 * enough room (at least 5x5 footprint), leaves a 1x1 central pillar rising above the water. Returns cells filled.
	 */
	private int carve(boolean fountain) {
		int x0 = sx, x1 = -1, z0 = sz, z1 = -1;
		for (int i = 0; i < shape.length; i++)
			if (!shape[i].equals("AIR")) {
				int x = i % sx, z = (i / sx) % sz;
				x0 = Math.min(x0, x);
				x1 = Math.max(x1, x);
				z0 = Math.min(z0, z);
				z1 = Math.max(z1, z);
			}
		if (x1 - x0 < 2 || z1 - z0 < 2)
			return 0;
		int area = (x1 - x0 + 1) * (z1 - z0 + 1), yT = -1;
		for (int y = sy - 1; y >= 0 && yT < 0; y--) {
			int c = 0;
			for (int z = z0; z <= z1; z++)
				for (int x = x0; x <= x1; x++)
					if (filled(x, y, z) && !PASSABLE.contains(at(x, y, z)))
						c++;
			if (2 * c >= area)
				yT = y;
		}
		if (yT < 0)
			return 0;
		boolean deep = yT >= 2;
		for (int z = z0 + 1; z < z1 && deep; z++)
			for (int x = x0 + 1; x < x1 && deep; x++)
				deep = filled(x, yT - 1, z) && filled(x, yT - 2, z);
		boolean pillar = fountain && x1 - x0 >= 4 && z1 - z0 >= 4;
		int cx = (x0 + x1) / 2, cz = (z0 + z1) / 2;
		int n = 0;
		for (int z = z0 + 1; z < z1; z++)
			for (int x = x0 + 1; x < x1; x++) {
				if (pillar && x == cx && z == cz) {
					int top = Math.min(sy - 1, yT + 2);
					for (int y = deep ? yT - 1 : yT; y <= top; y++)
						set(x, y, z, "FULL", "");
					for (int y = top + 1; y < sy; y++)
						set(x, y, z, "AIR", "");
					continue;
				}
				for (int y = yT + 1; y < sy; y++)
					set(x, y, z, "AIR", "");
				set(x, yT, z, "LIQUID", "");
				n++;
				if (deep) {
					set(x, yT - 1, z, "LIQUID", "");
					n++;
				}
			}
		return n;
	}

	/** Full blocks under the water and around it where something softer (or nothing) is there. */
	private void holdWater() {
		for (int y = 0; y < sy; y++)
			for (int z = 0; z < sz; z++)
				for (int x = 0; x < sx; x++) {
					if (!at(x, y, z).equals("LIQUID"))
						continue;
					int[][] n = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, -1, 0}};
					for (int[] d : n) {
						int xx = x + d[0], yy = y + d[1], zz = z + d[2];
						if (in(xx, yy, zz) && !at(xx, yy, zz).equals("LIQUID") && !solid(at(xx, yy, zz)))
							set(xx, yy, zz, "FULL", "");
					}
					// a lid of slabs or stairs right above the water goes
					if (in(x, y + 1, z) && (at(x, y + 1, z).equals("SLAB") || at(x, y + 1, z).equals("STAIRS") || at(x, y + 1, z).equals("CARPET")))
						set(x, y + 1, z, "AIR", "");
				}
	}

	/** For tests: the shapes as a compact string, one layer per line group. */
	String dump() {
		StringBuilder b = new StringBuilder();
		for (int y = 0; y < sy; y++) {
			for (int z = 0; z < sz; z++) {
				char[] row = new char[sx];
				Arrays.fill(row, '.');
				for (int x = 0; x < sx; x++)
					row[x] = at(x, y, z).equals("AIR") ? '.' : at(x, y, z).charAt(0);
				b.append(row).append('\n');
			}
			b.append('\n');
		}
		return b.toString();
	}
}
