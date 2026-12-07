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
 * <li>A small furnisher puts a bed, a chest, a crafting table, a furnace and a lantern on indoor floor cells along a wall,
 * away from doors, for each that the build does not have yet.</li>
 * </ol>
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
		public int stairsToWall, stairsRemoved, stairsTurned, floating, furnitureRemoved, furniturePlaced;

		@Override
		public String toString() {
			return "stairs to wall " + stairsToWall + ", stairs removed " + stairsRemoved + ", roof stairs turned " + stairsTurned + ", floating "
					+ floating + ", furniture removed " + furnitureRemoved + ", placed " + furniturePlaced;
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
		removeOutdoorFurniture();
		furnish(furniture);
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
