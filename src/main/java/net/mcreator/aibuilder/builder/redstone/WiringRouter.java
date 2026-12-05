package net.mcreator.aibuilder.builder.redstone;

import java.util.*;

/**
 * Routes redstone wire on one layer (y = 1 on a stone floor) between placed parts (misc/docs/REDSTONE.md section 4).
 * Grid coordinates are x (east) and z (south). A* per sink, 4-connected, small cost per turn. Clearance: a wire cell may not
 * touch a wire or part of another net; parts only accept wire at their declared ports. Repeaters keep the signal strength up.
 */
public final class WiringRouter {
	/** Directions: north (-z), east (+x), south (+z), west (-x). */
	static final int[] DX = {0, 1, 0, -1}, DZ = {-1, 0, 1, 0};
	static final String[] DIR = {"north", "east", "south", "west"};

	/** A part: a solid gate block, torch, lever or lamp. {@code sourceNet}: the net it drives (torch, lever), else -1. */
	record Part(String kind, int sourceNet) {
	}

	/** Where a net must end: the port cell (wire pointing into the part) and the cell it must be entered from. */
	record Sink(int net, long port, long approach) {
	}

	final Map<Long, Part> parts = new HashMap<>();
	/** Input port cell -> net allowed there. */
	final Map<Long, Integer> inPorts = new HashMap<>();
	/** Cells kept free for a net (ports, approach cells, source cells) until it is routed. */
	final Map<Long, Integer> reserved = new HashMap<>();
	/** Placed wire: cell -> net. */
	final Map<Long, Integer> wire = new LinkedHashMap<>();
	/** Placed repeaters: cell -> facing (input side). */
	final Map<Long, String> repeaters = new LinkedHashMap<>();
	/** Signal strength of each wire cell (repeater cells: 16, so the next wire has 15). */
	final Map<Long, Integer> strength = new HashMap<>();
	/** Repeaters on the way to each sink port, for the test wait time. */
	final Map<Long, Integer> repeatersTo = new HashMap<>();
	private final Map<Integer, Set<Long>> tree = new HashMap<>();
	private final int minX, maxX, minZ, maxZ;

	WiringRouter(int minX, int maxX, int minZ, int maxZ) {
		this.minX = minX;
		this.maxX = maxX;
		this.minZ = minZ;
		this.maxZ = maxZ;
	}

	static long key(int x, int z) {
		return ((long) x << 32) | (z & 0xffffffffL);
	}

	static int x(long k) {
		return (int) (k >> 32);
	}

	static int z(long k) {
		return (int) k;
	}

	static long step(long k, int d) {
		return key(x(k) + DX[d], z(k) + DZ[d]);
	}

	void part(int x, int z, String kind, int sourceNet) {
		parts.put(key(x, z), new Part(kind, sourceNet));
	}

	/** The first wire cell of a net, next to its torch or lever (strength 15). */
	void source(int net, int x, int z) {
		long k = key(x, z);
		reserved.put(k, net);
		tree.computeIfAbsent(net, n -> new LinkedHashSet<>()).add(k);
	}

	Sink sink(int net, int portX, int portZ, int approachX, int approachZ) {
		long p = key(portX, portZ), a = key(approachX, approachZ);
		inPorts.put(p, net);
		reserved.put(p, net);
		reserved.put(a, net);
		return new Sink(net, p, a);
	}

	private boolean inBounds(long k) {
		return x(k) >= minX && x(k) <= maxX && z(k) >= minZ && z(k) <= maxZ;
	}

	/** May net n put wire at cell c? */
	boolean canUse(long c, int n, long approachOk) {
		if (!inBounds(c) || parts.containsKey(c) || wire.containsKey(c) || repeaters.containsKey(c))
			return false;
		Integer r = reserved.get(c);
		if (r != null && r != n)
			return false;
		if (inPorts.containsKey(c))
			return false; // ports are only entered as the last cell of their own route
		for (int d = 0; d < 4; d++) {
			long nb = step(c, d);
			Integer w = wire.get(nb);
			if (w == null)
				w = repeaterNet.get(nb);
			if (w == null)
				w = reserved.get(nb);
			if (w != null && w != n)
				return false; // touching another net's wire, port or source cell
			Part p = parts.get(nb);
			if (p != null && p.sourceNet() != n)
				return false; // wire only touches the torch or lever that drives it
			Integer ip = inPorts.get(nb);
			if (ip != null && ip == n && c != approachOk)
				return false; // a port's only wire neighbour is its approach cell, so it points straight into the part
		}
		return true;
	}

	private final Map<Long, Integer> repeaterNet = new HashMap<>();

	/** Routes one sink from its net's tree. Returns false if there is no path or the signal can't reach. */
	boolean route(Sink s) {
		Set<Long> starts = tree.get(s.net());
		if (starts == null || starts.isEmpty())
			return false;
		// the source cell itself starts at 15
		for (long st : starts)
			strength.putIfAbsent(st, 15);
		List<Long> path = astar(starts, s);
		if (path == null)
			return false;
		path.add(s.port());
		// place wire, adding repeaters on straight cells before the strength gets too low
		int str = strength.get(path.get(0));
		int reps = repeatersTo.getOrDefault(path.get(0), 0);
		for (int i = 1; i < path.size(); i++) {
			long c = path.get(i);
			int next = str - 1;
			boolean last = i == path.size() - 1;
			boolean straight = !last && x(path.get(i - 1)) - x(c) == x(c) - x(path.get(i + 1)) && z(path.get(i - 1)) - z(c) == z(c) - z(path.get(i + 1));
			// a repeater here if the wire would get weak, or would be too weak by the end of this path
			if (!last && straight && next <= 2) {
				int inSide = dirTo(c, path.get(i - 1));
				repeaters.put(c, DIR[inSide]);
				repeaterNet.put(c, s.net());
				reserved.remove(c);
				strength.put(c, 16);
				str = 16;
				reps++;
				continue;
			}
			if (next < 1)
				return false;
			wire.put(c, s.net());
			reserved.remove(c);
			strength.merge(c, next, Math::max);
			repeatersTo.put(c, reps);
			tree.get(s.net()).add(c);
			str = next;
		}
		// make sure the first source cell is recorded as wire
		long first = path.get(0);
		if (!wire.containsKey(first) && !repeaters.containsKey(first)) {
			wire.put(first, s.net());
			reserved.remove(first);
		}
		return true;
	}

	private static int dirTo(long from, long to) {
		for (int d = 0; d < 4; d++)
			if (step(from, d) == to)
				return d;
		throw new IllegalStateException("cells are not neighbours");
	}

	/** A* from any tree cell to the sink's approach cell. State = cell + direction of arrival (for the turn cost). */
	private List<Long> astar(Set<Long> starts, Sink s) {
		long goal = s.approach();
		record St(long cell, int dir) {
		}
		Map<St, Double> g = new HashMap<>();
		Map<St, St> prev = new HashMap<>();
		PriorityQueue<Object[]> open = new PriorityQueue<>(Comparator.comparingDouble(o -> (double) o[0]));
		for (long st : starts) {
			if (repeaters.containsKey(st))
				continue;
			St s0 = new St(st, -1);
			g.put(s0, 0.0);
			open.add(new Object[]{h(st, goal), s0});
		}
		while (!open.isEmpty()) {
			Object[] top = open.poll();
			St cur = (St) top[1];
			double gc = g.get(cur);
			if ((double) top[0] > gc + h(cur.cell(), goal) + 1e-9)
				continue;
			if (cur.cell() == goal) {
				LinkedList<Long> path = new LinkedList<>();
				for (St p = cur; p != null; p = prev.get(p))
					path.addFirst(p.cell());
				return new ArrayList<>(path);
			}
			for (int d = 0; d < 4; d++) {
				long nb = step(cur.cell(), d);
				if (!canUse(nb, s.net(), goal))
					continue;
				// the approach cell must lead straight into the port: enter it so the port is next
				double cost = 1 + (cur.dir() >= 0 && cur.dir() != d ? 0.4 : 0);
				St ns = new St(nb, d);
				double ng = gc + cost;
				if (ng < g.getOrDefault(ns, Double.MAX_VALUE)) {
					g.put(ns, ng);
					prev.put(ns, cur);
					open.add(new Object[]{ng + h(nb, goal), ns});
				}
			}
		}
		return null;
	}

	private static double h(long a, long b) {
		return Math.abs(x(a) - x(b)) + Math.abs(z(a) - z(b));
	}

	int maxRepeatersTo(Collection<Long> ports) {
		int m = 0;
		for (long p : ports)
			m = Math.max(m, repeatersTo.getOrDefault(p, 0));
		return m;
	}
}
