package net.mcreator.aibuilder.builder.redstone;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.*;

/**
 * Compiles a {@link LogicSpec} into a plan (misc/docs/REDSTONE.md): expressions -> NOR netlist -> rows of parts -> wires
 * ({@link WiringRouter}) -> plan JSON with truth-table tests. No model involved. Plan frame: +x east, +z south; levers on the
 * south edge (the player's side), lamps on the north edge, signal running north.
 */
public final class LogicCompiler {
	/** A netlist node: an input (lever) or a NOR of up to three nodes. */
	static final class Node {
		final int id, input;
		final int[] in;
		final int depth;

		Node(int id, int input, int[] in, int depth) {
			this.id = id;
			this.input = input;
			this.in = in;
			this.depth = depth;
		}

		boolean isInput() {
			return input >= 0;
		}
	}

	public record Result(String planJson, int gates, int repeaters, int width, int depth, int length, String netlist) {
	}

	private final LogicSpec spec;
	private final List<Node> nodes = new ArrayList<>();
	private final Map<String, Integer> hash = new HashMap<>();
	private final int[] outNode;

	private LogicCompiler(LogicSpec spec) {
		this.spec = spec;
		for (int i = 0; i < spec.inputs.size(); i++)
			nodes.add(new Node(i, i, new int[0], 0));
		outNode = new int[spec.outputs.size()];
		for (int i = 0; i < outNode.length; i++)
			outNode[i] = build(spec.outputs.get(i).expr());
	}

	public static Result compile(LogicSpec spec) {
		LogicCompiler c = new LogicCompiler(spec);
		c.selfCheck();
		return c.layout();
	}

	// ------------------------------------------------------------------ netlist

	private int build(LogicSpec.Expr e) {
		return switch (e) {
			case LogicSpec.Var v -> spec.inputs.indexOf(v.name());
			case LogicSpec.Not n -> not(build(n.e()));
			case LogicSpec.And a -> {
				List<Integer> terms = new ArrayList<>();
				flatten(a, LogicSpec.And.class, terms);
				List<Integer> negated = new ArrayList<>();
				for (int t : terms)
					negated.add(not(t));
				yield nor(negated); // AND = NOR of the negations
			}
			case LogicSpec.Or o -> {
				List<Integer> terms = new ArrayList<>();
				flatten(o, LogicSpec.Or.class, terms);
				yield not(nor(terms));
			}
			case LogicSpec.Xor x -> {
				// four-NOR XNOR, then NOT: n1 = NOR(a,b), n2 = NOR(a,n1), n3 = NOR(b,n1), xnor = NOR(n2,n3)
				int a = build(x.a()), b = build(x.b());
				int n1 = nor(List.of(a, b));
				yield not(nor(List.of(nor(List.of(a, n1)), nor(List.of(b, n1)))));
			}
		};
	}

	private void flatten(LogicSpec.Expr e, Class<?> op, List<Integer> out) {
		if (op.isInstance(e)) {
			LogicSpec.Expr l = e instanceof LogicSpec.And a ? a.a() : ((LogicSpec.Or) e).a();
			LogicSpec.Expr r = e instanceof LogicSpec.And a ? a.b() : ((LogicSpec.Or) e).b();
			flatten(l, op, out);
			flatten(r, op, out);
		} else
			out.add(build(e));
	}

	private int not(int x) {
		Node n = nodes.get(x);
		if (!n.isInput() && n.in.length == 1)
			return n.in[0]; // NOT NOT x = x
		return nor(List.of(x));
	}

	private int nor(List<Integer> ins) {
		List<Integer> list = new ArrayList<>(new TreeSet<>(ins)); // NOR(a, a) = NOR(a)
		while (list.size() > 3) { // a gate block has three input sides: NOR(a,b,c,d) = NOR(OR(a,b),c,d)
			int or = not(nor(List.of(list.get(0), list.get(1))));
			list = new ArrayList<>(new TreeSet<>(list.subList(2, list.size())));
			list.add(0, or);
			list = new ArrayList<>(new TreeSet<>(list));
		}
		String key = list.toString();
		Integer have = hash.get(key);
		if (have != null)
			return have;
		int depth = 0;
		int[] in = new int[list.size()];
		for (int i = 0; i < in.length; i++) {
			in[i] = list.get(i);
			depth = Math.max(depth, nodes.get(in[i]).depth);
		}
		Node n = new Node(nodes.size(), -1, in, depth + 1);
		nodes.add(n);
		hash.put(key, n.id);
		return n.id;
	}

	private boolean[] evaluate(int bits) {
		boolean[] v = new boolean[nodes.size()];
		for (Node n : nodes) {
			if (n.isInput())
				v[n.id] = (bits >> n.input & 1) == 1;
			else {
				boolean any = false;
				for (int i : n.in)
					any |= v[i];
				v[n.id] = !any;
			}
		}
		return v;
	}

	/** The netlist must give the same truth table as the expressions (catches compiler bugs before anything is built). */
	private void selfCheck() {
		for (int bits = 0; bits < 1 << spec.inputs.size(); bits++) {
			boolean[] v = evaluate(bits);
			Map<String, Boolean> a = spec.assignment(bits);
			for (int o = 0; o < outNode.length; o++)
				if (v[outNode[o]] != spec.outputs.get(o).expr().eval(a))
					throw new IllegalStateException("compiler bug: netlist differs from " + spec.outputs.get(o).name() + " for inputs " + a);
		}
	}

	// ------------------------------------------------------------------ layout + routing

	private Result layout() {
		Set<Integer> used = new TreeSet<>();
		Deque<Integer> todo = new ArrayDeque<>();
		for (int o : outNode)
			todo.add(o);
		for (int i = 0; i < spec.inputs.size(); i++)
			used.add(i);
		while (!todo.isEmpty()) {
			int id = todo.pop();
			if (used.add(id) || nodes.get(id).isInput())
				for (int i : nodes.get(id).in)
					todo.add(i);
		}
		List<Node> gates = used.stream().map(nodes::get).filter(n -> !n.isInput()).toList();
		int depth = gates.stream().mapToInt(n -> n.depth).max().orElse(0);
		int[][] spacings = {{6, 6}, {7, 8}, {8, 9}, {9, 11}};
		Random rnd = new Random(7);
		String lastError = "no layout tried";
		for (int[] sp : spacings)
			for (int attempt = 0; attempt < 8; attempt++) {
				try {
					Result r = tryLayout(gates, depth, sp[0], sp[1], attempt == 0 ? null : rnd);
					if (r != null)
						return r;
					lastError = "a wire could not be routed";
				} catch (IllegalStateException e) {
					lastError = e.getMessage();
				}
			}
		throw new IllegalArgumentException("could not lay out the circuit (" + lastError + "); it may need a wire crossing, which the prototype can't build yet");
	}

	private Result tryLayout(List<Node> gates, int depth, int rowGap, int colGap, Random shuffle) {
		int margin = 3;
		// rows: index 0 = levers (south), 1..depth = gate depths, depth + 1 = lamps (north)
		List<List<Integer>> rows = new ArrayList<>();
		List<Integer> levers = new ArrayList<>();
		for (int i = 0; i < spec.inputs.size(); i++)
			levers.add(i);
		rows.add(levers);
		for (int d = 1; d <= depth; d++) {
			List<Integer> row = new ArrayList<>();
			for (Node g : gates)
				if (g.depth == d)
					row.add(g.id);
			rows.add(row);
		}
		List<Integer> lamps = new ArrayList<>();
		for (int o = 0; o < outNode.length; o++)
			lamps.add(-1 - o); // lamps as negative ids
		rows.add(lamps);
		int maxRow = rows.stream().mapToInt(List::size).max().orElse(1);
		int width = (maxRow - 1) * colGap;

		Map<Integer, Integer> xOf = new HashMap<>(); // node id or lamp id -> x
		Map<Integer, Integer> zOf = new HashMap<>();
		int zLamp = margin;
		for (int r = 0; r < rows.size(); r++) {
			List<Integer> row = rows.get(r);
			int z = zLamp + (rows.size() - 1 - r) * rowGap;
			if (r > 0) { // order by the mean x of the sources (fewer crossings), or shuffled on later attempts
				Map<Integer, Double> bary = new HashMap<>();
				for (int id : row) {
					int[] src = id >= 0 ? nodes.get(id).in : new int[]{outNode[-1 - id]};
					bary.put(id, Arrays.stream(src).mapToDouble(s -> xOf.getOrDefault(s, 0)).average().orElse(0));
				}
				row.sort(Comparator.comparingDouble(bary::get));
				if (shuffle != null && row.size() > 1 && shuffle.nextBoolean())
					Collections.swap(row, shuffle.nextInt(row.size()), shuffle.nextInt(row.size()));
			}
			int offset = margin + 2 + (width - (row.size() - 1) * colGap) / 2;
			for (int i = 0; i < row.size(); i++) {
				xOf.put(row.get(i), offset + i * colGap);
				zOf.put(row.get(i), z);
			}
		}
		int maxX = margin + 2 + width + margin + 2, maxZ = zOf.get(0) + margin;
		WiringRouter router = new WiringRouter(0, maxX, 0, maxZ);

		// parts and source cells; net id = node id
		for (int i = 0; i < spec.inputs.size(); i++) {
			int x = xOf.get(i), z = zOf.get(i);
			router.part(x, z, "lever", i);
			router.source(i, x, z - 1);
		}
		for (Node g : gates) {
			int x = xOf.get(g.id), z = zOf.get(g.id);
			router.part(x, z, "block", -1);
			router.part(x, z - 1, "torch", g.id);
			router.source(g.id, x, z - 2);
		}
		for (int o = 0; o < outNode.length; o++)
			router.part(xOf.get(-1 - o), zOf.get(-1 - o), "lamp", -1);

		// sinks: gate inputs (west / south / east by source position), lamp inputs (south)
		List<WiringRouter.Sink> sinks = new ArrayList<>();
		List<Long> lampPorts = new ArrayList<>();
		for (Node g : gates) {
			int x = xOf.get(g.id), z = zOf.get(g.id);
			List<Integer> src = new ArrayList<>();
			for (int s : g.in)
				src.add(s);
			src.sort(Comparator.comparingInt(xOf::get));
			char[] sides = switch (src.size()) {
				case 1 -> new char[]{'S'};
				case 2 -> new char[]{'W', 'E'};
				default -> new char[]{'W', 'S', 'E'};
			};
			for (int i = 0; i < src.size(); i++)
				sinks.add(switch (sides[i]) {
					case 'W' -> router.sink(src.get(i), x - 1, z, x - 2, z);
					case 'E' -> router.sink(src.get(i), x + 1, z, x + 2, z);
					default -> router.sink(src.get(i), x, z + 1, x, z + 2);
				});
		}
		for (int o = 0; o < outNode.length; o++) {
			int x = xOf.get(-1 - o), z = zOf.get(-1 - o);
			WiringRouter.Sink s = router.sink(outNode[o], x, z + 1, x, z + 2);
			sinks.add(s);
			lampPorts.add(s.port());
		}
		// shortest first
		sinks.sort(Comparator.comparingInt(s -> Math.abs(WiringRouter.x(s.approach()) - xOf.get(s.net())) + Math.abs(WiringRouter.z(s.approach()) - zOf.get(s.net()))));
		for (WiringRouter.Sink s : sinks)
			if (!router.route(s))
				return null;

		// tests: all levers off, then one lever per step in Gray-code order
		int reps = router.repeaters.size();
		int wait = Math.min(60, Math.max(10, 4 + 2 * depth + 2 * router.maxRepeatersTo(lampPorts))); // at least 10 ticks so torches never burn out
		JsonArray tests = new JsonArray();
		int prev = 0;
		tests.add(test("all levers off", null, wait, 0, xOf, zOf));
		for (int step = 1; step < 1 << spec.inputs.size(); step++) {
			int gray = step ^ (step >> 1);
			int flipped = Integer.numberOfTrailingZeros(gray ^ prev);
			boolean on = (gray >> flipped & 1) == 1;
			tests.add(test("lever " + spec.inputs.get(flipped) + " " + (on ? "on" : "off") + " (" + describe(gray) + ")",
					new int[]{xOf.get(flipped), zOf.get(flipped)}, wait, gray, xOf, zOf));
			prev = gray;
		}

		// plan JSON
		Map<String, List<int[]>> byBlock = new LinkedHashMap<>();
		for (Map.Entry<Long, WiringRouter.Part> e : router.parts.entrySet()) {
			String b = switch (e.getValue().kind()) {
				case "lever" -> "minecraft:lever[face=floor,facing=north]";
				case "block" -> "minecraft:stone";
				case "torch" -> "minecraft:redstone_wall_torch[facing=north]";
				default -> "minecraft:redstone_lamp";
			};
			byBlock.computeIfAbsent(b, k -> new ArrayList<>()).add(new int[]{WiringRouter.x(e.getKey()), 1, WiringRouter.z(e.getKey())});
		}
		for (long c : router.wire.keySet())
			byBlock.computeIfAbsent("minecraft:redstone_wire", k -> new ArrayList<>()).add(new int[]{WiringRouter.x(c), 1, WiringRouter.z(c)});
		for (Map.Entry<Long, String> e : router.repeaters.entrySet())
			byBlock.computeIfAbsent("minecraft:repeater[facing=" + e.getValue() + ",delay=1]", k -> new ArrayList<>())
					.add(new int[]{WiringRouter.x(e.getKey()), 1, WiringRouter.z(e.getKey())});
		JsonObject root = new JsonObject();
		root.addProperty("name", "logic: " + spec.outputs.stream().map(LogicSpec.Output::name).reduce((a, b) -> a + ", " + b).orElse("circuit"));
		String netlist = netlistText(gates);
		root.addProperty("design", "Compiled by the redstone compiler (no model). " + spec + " Netlist: " + netlist);
		JsonArray ops = new JsonArray();
		JsonObject floor = new JsonObject();
		floor.addProperty("op", "fill");
		floor.add("from", arr(0, 0, 0));
		floor.add("to", arr(maxX, 0, maxZ));
		floor.addProperty("block", "minecraft:smooth_stone");
		ops.add(floor);
		for (Map.Entry<String, List<int[]>> e : byBlock.entrySet()) {
			JsonObject op = new JsonObject();
			op.addProperty("op", "blocks");
			op.addProperty("block", e.getKey());
			JsonArray ps = new JsonArray();
			for (int[] p : e.getValue())
				ps.add(arr(p[0], p[1], p[2]));
			op.add("positions", ps);
			ops.add(op);
		}
		root.add("ops", ops);
		root.add("tests", tests);
		return new Result(root.toString(), gates.size(), reps, maxX + 1, depth, maxZ + 1, netlist);
	}

	private JsonObject test(String name, int[] lever, int wait, int bits, Map<Integer, Integer> xOf, Map<Integer, Integer> zOf) {
		JsonObject t = new JsonObject();
		t.addProperty("name", name);
		JsonObject action = new JsonObject();
		if (lever == null)
			action.addProperty("type", "none");
		else {
			action.addProperty("type", "toggle_lever");
			action.add("pos", arr(lever[0], 1, lever[1]));
		}
		t.add("action", action);
		t.addProperty("wait_ticks", wait);
		JsonArray ex = new JsonArray();
		Map<String, Boolean> a = spec.assignment(bits);
		for (int o = 0; o < outNode.length; o++) {
			JsonObject e = new JsonObject();
			e.add("pos", arr(xOf.get(-1 - o), 1, zOf.get(-1 - o)));
			e.addProperty("property", "lit");
			e.addProperty("equals", String.valueOf(spec.outputs.get(o).expr().eval(a)));
			ex.add(e);
		}
		t.add("expect", ex);
		return t;
	}

	private String describe(int bits) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < spec.inputs.size(); i++)
			sb.append(i == 0 ? "" : " ").append(spec.inputs.get(i)).append('=').append(bits >> i & 1);
		return sb.toString();
	}

	private String netlistText(List<Node> gates) {
		StringBuilder sb = new StringBuilder();
		for (Node g : gates) {
			sb.append(name(g.id)).append(" = NOR(");
			for (int i = 0; i < g.in.length; i++)
				sb.append(i == 0 ? "" : ", ").append(name(g.in[i]));
			sb.append("); ");
		}
		for (int o = 0; o < outNode.length; o++)
			sb.append(spec.outputs.get(o).name()).append(" <- ").append(name(outNode[o])).append("; ");
		return sb.toString().trim();
	}

	private String name(int id) {
		Node n = nodes.get(id);
		return n.isInput() ? spec.inputs.get(n.input) : "g" + id;
	}

	private static JsonArray arr(int x, int y, int z) {
		JsonArray a = new JsonArray();
		a.add(x);
		a.add(y);
		a.add(z);
		return a;
	}
}
