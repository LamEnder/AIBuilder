package net.mcreator.aibuilder.builder.redstone;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a redstone circuit should do (misc/docs/REDSTONE.md section 1): lever inputs and lamp outputs, each output a boolean
 * expression over the inputs. From JSON ({"inputs":[{"name":"a","type":"lever"}],"outputs":[{"name":"light","type":"lamp","expr":"a and not b"}]})
 * or from text ("light = a and not b; other = a or b").
 */
public final class LogicSpec {
	public static final int MAX_INPUTS = 4, MAX_OUTPUTS = 4;

	public sealed interface Expr permits Var, Not, And, Or, Xor {
		boolean eval(Map<String, Boolean> v);
	}

	public record Var(String name) implements Expr {
		public boolean eval(Map<String, Boolean> v) {
			return v.get(name);
		}

		public String toString() {
			return name;
		}
	}

	public record Not(Expr e) implements Expr {
		public boolean eval(Map<String, Boolean> v) {
			return !e.eval(v);
		}

		public String toString() {
			return "not " + e;
		}
	}

	public record And(Expr a, Expr b) implements Expr {
		public boolean eval(Map<String, Boolean> v) {
			return a.eval(v) && b.eval(v);
		}

		public String toString() {
			return "(" + a + " and " + b + ")";
		}
	}

	public record Or(Expr a, Expr b) implements Expr {
		public boolean eval(Map<String, Boolean> v) {
			return a.eval(v) || b.eval(v);
		}

		public String toString() {
			return "(" + a + " or " + b + ")";
		}
	}

	public record Xor(Expr a, Expr b) implements Expr {
		public boolean eval(Map<String, Boolean> v) {
			return a.eval(v) ^ b.eval(v);
		}

		public String toString() {
			return "(" + a + " xor " + b + ")";
		}
	}

	public record Output(String name, String type, Expr expr) {
	}

	public final List<String> inputs;
	public final List<Output> outputs;

	private LogicSpec(List<String> inputs, List<Output> outputs) {
		this.inputs = inputs;
		this.outputs = outputs;
	}

	/** "light = a and not b; other = a or b" (a bare expression gets the name "out"). */
	public static LogicSpec parseText(String text) {
		List<Output> outs = new ArrayList<>();
		int n = 0;
		for (String part : text.split(";")) {
			if (part.isBlank())
				continue;
			n++;
			String name = n == 1 ? "out" : "out" + n, expr = part;
			int eq = part.indexOf('=');
			if (eq >= 0) {
				name = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
				expr = part.substring(eq + 1);
			}
			outs.add(new Output(name, "lamp", new Parser(expr).parse()));
		}
		return build(null, outs);
	}

	public static LogicSpec fromJson(JsonObject o) {
		List<String> ins = null;
		if (o.has("inputs") && o.get("inputs").isJsonArray()) {
			ins = new ArrayList<>();
			for (JsonElement e : o.getAsJsonArray("inputs")) {
				JsonObject i = e.getAsJsonObject();
				String type = i.has("type") ? i.get("type").getAsString() : "lever";
				if (!type.equals("lever"))
					throw new IllegalArgumentException("input type \"" + type + "\" is not supported yet (only lever)");
				ins.add(i.get("name").getAsString().toLowerCase(Locale.ROOT));
			}
		}
		List<Output> outs = new ArrayList<>();
		JsonArray arr = o.getAsJsonArray("outputs");
		if (arr == null)
			throw new IllegalArgumentException("the spec needs \"outputs\"");
		for (JsonElement e : arr) {
			JsonObject out = e.getAsJsonObject();
			String type = out.has("type") ? out.get("type").getAsString() : "lamp";
			if (!type.equals("lamp"))
				throw new IllegalArgumentException("output type \"" + type + "\" is not supported yet (only lamp)");
			outs.add(new Output(out.get("name").getAsString().toLowerCase(Locale.ROOT), type, new Parser(out.get("expr").getAsString()).parse()));
		}
		return build(ins, outs);
	}

	private static LogicSpec build(List<String> declared, List<Output> outs) {
		if (outs.isEmpty())
			throw new IllegalArgumentException("no outputs");
		if (outs.size() > MAX_OUTPUTS)
			throw new IllegalArgumentException("at most " + MAX_OUTPUTS + " outputs in this prototype");
		LinkedHashSet<String> used = new LinkedHashSet<>();
		for (Output o : outs)
			collect(o.expr(), used);
		List<String> ins = new ArrayList<>();
		if (declared != null) {
			for (String v : used)
				if (!declared.contains(v))
					throw new IllegalArgumentException("\"" + v + "\" is used but not declared as an input");
			ins.addAll(declared);
		} else
			ins.addAll(used);
		if (ins.size() > MAX_INPUTS)
			throw new IllegalArgumentException("at most " + MAX_INPUTS + " inputs in this prototype");
		Set<String> names = new HashSet<>(ins);
		for (Output o : outs)
			if (!names.add(o.name()))
				throw new IllegalArgumentException("the name \"" + o.name() + "\" is used twice");
		return new LogicSpec(List.copyOf(ins), List.copyOf(outs));
	}

	private static void collect(Expr e, Set<String> out) {
		switch (e) {
			case Var v -> out.add(v.name());
			case Not n -> collect(n.e(), out);
			case And a -> {
				collect(a.a(), out);
				collect(a.b(), out);
			}
			case Or o -> {
				collect(o.a(), out);
				collect(o.b(), out);
			}
			case Xor x -> {
				collect(x.a(), out);
				collect(x.b(), out);
			}
		}
	}

	public Map<String, Boolean> assignment(int bits) {
		Map<String, Boolean> v = new HashMap<>();
		for (int i = 0; i < inputs.size(); i++)
			v.put(inputs.get(i), (bits >> i & 1) == 1);
		return v;
	}

	@Override
	public String toString() {
		StringBuilder sb = new StringBuilder("inputs " + inputs + ";");
		for (Output o : outputs)
			sb.append(' ').append(o.name()).append(" = ").append(o.expr()).append(';');
		return sb.toString();
	}

	/** or := xor ('or' xor)* ; xor := and ('xor' and)* ; and := unary ('and' unary)* ; unary := 'not' unary | '(' or ')' | name */
	private static final class Parser {
		private static final Pattern TOKEN = Pattern.compile("\\s*(\\(|\\)|&&|\\|\\||[&|!~^]|[A-Za-z_][A-Za-z0-9_]*)");
		private final List<String> tokens = new ArrayList<>();
		private int pos;

		Parser(String s) {
			Matcher m = TOKEN.matcher(s);
			int at = 0;
			while (at < s.length()) {
				if (s.substring(at).isBlank())
					break;
				if (!m.find(at) || m.start() != at)
					throw new IllegalArgumentException("can't read \"" + s.substring(at).trim() + "\" in \"" + s.trim() + "\"");
				String t = m.group(1).toLowerCase(Locale.ROOT);
				tokens.add(switch (t) {
					case "&", "&&" -> "and";
					case "|", "||" -> "or";
					case "!", "~" -> "not";
					case "^" -> "xor";
					default -> t;
				});
				at = m.end();
			}
		}

		Expr parse() {
			if (tokens.isEmpty())
				throw new IllegalArgumentException("empty expression");
			Expr e = or();
			if (pos < tokens.size())
				throw new IllegalArgumentException("unexpected \"" + tokens.get(pos) + "\"");
			return e;
		}

		private Expr or() {
			Expr e = xor();
			while (accept("or"))
				e = new Or(e, xor());
			return e;
		}

		private Expr xor() {
			Expr e = and();
			while (accept("xor"))
				e = new Xor(e, and());
			return e;
		}

		private Expr and() {
			Expr e = unary();
			while (accept("and"))
				e = new And(e, unary());
			return e;
		}

		private Expr unary() {
			if (accept("not"))
				return new Not(unary());
			if (accept("(")) {
				Expr e = or();
				if (!accept(")"))
					throw new IllegalArgumentException("missing \")\"");
				return e;
			}
			if (pos >= tokens.size())
				throw new IllegalArgumentException("the expression ends too early");
			String t = tokens.get(pos++);
			if (Set.of("and", "or", "xor", "not", "(", ")").contains(t))
				throw new IllegalArgumentException("unexpected \"" + t + "\"");
			return new Var(t);
		}

		private boolean accept(String t) {
			if (pos < tokens.size() && tokens.get(pos).equals(t)) {
				pos++;
				return true;
			}
			return false;
		}
	}
}
