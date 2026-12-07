package net.mcreator.aibuilder.builder.gen;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * The trained voxel generator (roadmap Phase C), run with ONNX Runtime on the CPU.
 * Files in config/aibuilder/generator/ (written by misc/train/voxel/export_onnx.py --install):
 * maskgit_step.onnx, vq_decoder.onnx and generator.json (sizes, vocabularies, decode settings).
 * The MaskGIT decoding loop runs here, exactly like MaskGIT.generate in misc/train/voxel/model.py.
 * Thread-safe; generation takes about 3 s with the full-size model, so call it off the server thread (see {@link #warm}).
 */
public final class VoxelGenerator {
	private static final Pattern WORD = Pattern.compile("[a-z0-9]+");
	private static final int CACHE_SIZE = 32; // a composed build has up to 12 parts; edits reuse the unchanged ones
	private static @Nullable VoxelGenerator instance;
	private static @Nullable String loadError;
	private static final Map<String, Grid> CACHE = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Grid> e) {
			return size() > CACHE_SIZE;
		}
	});

	public final int grid, side, codebook, maskId, textBuckets, textTokens, decodeSteps;
	public final List<String> shapes, orientations;
	private final OrtEnvironment env;
	private final OrtSession step, decoder;
	/** True if vq_decoder.onnx takes a "shape_bias" input (added to the shape logits before argmax). */
	private final boolean decoderBias;
	private final int stairsId, slabId;

	/** Generated channels, axes [y][z][x], each grid^3. Shape ids follow VoxelExporter.Shape order. */
	public record Grid(int size, byte[] shape, short[] orient, byte[] slot) {
		public int index(int x, int y, int z) {
			return (y * size + z) * size + x;
		}
	}

	/** What to generate. Size is x (east-west), y (height), z (north-south), each 1..grid. */
	public record Request(String prompt, List<String> words, int sx, int sy, int sz, long seed) {
		String key() {
			return prompt + "|" + words + "|" + sx + "x" + sy + "x" + sz + "|" + seed;
		}
	}

	private VoxelGenerator(Path dir) throws IOException, OrtException {
		JsonObject meta = JsonParser.parseString(Files.readString(dir.resolve("generator.json"), StandardCharsets.UTF_8)).getAsJsonObject();
		grid = meta.get("grid").getAsInt();
		side = meta.get("code_side").getAsInt();
		codebook = meta.get("codebook_size").getAsInt();
		maskId = meta.get("mask_id").getAsInt();
		textBuckets = meta.get("text_buckets").getAsInt();
		textTokens = meta.get("text_tokens").getAsInt();
		decodeSteps = meta.get("decode_steps").getAsInt();
		shapes = strings(meta.getAsJsonArray("shapes"));
		orientations = strings(meta.getAsJsonArray("orientations"));
		if (shapes.isEmpty() || orientations.isEmpty())
			throw new IOException("generator.json has no shapes/orientations (export it again with the current export_onnx.py)");
		env = OrtEnvironment.getEnvironment();
		OrtSession.SessionOptions opt = new OrtSession.SessionOptions();
		opt.setIntraOpNumThreads(Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));
		step = env.createSession(dir.resolve("maskgit_step.onnx").toString(), opt);
		decoder = env.createSession(dir.resolve("vq_decoder.onnx").toString(), opt);
		decoderBias = decoder.getInputNames().contains("shape_bias");
		stairsId = shapeIndex("stairs");
		slabId = shapeIndex("slab");
		checkHash(meta);
	}

	/** Index of a shape class in generator.json "shapes" (entries look like "stairs:material"), or -1. */
	private int shapeIndex(String name) {
		for (int i = 0; i < shapes.size(); i++)
			if (shapes.get(i).split(":")[0].equalsIgnoreCase(name))
				return i;
		return -1;
	}

	public static Path dir() {
		return AIBuilderConfig.dir().resolve("generator");
	}

	/** True if the model files are installed and load. Loads them on first call. */
	public static boolean available() {
		return get() != null;
	}

	public static @Nullable String loadError() {
		return loadError;
	}

	public static synchronized @Nullable VoxelGenerator get() {
		if (instance != null || loadError != null)
			return instance;
		Path d = dir();
		if (!Files.exists(d.resolve("generator.json"))) {
			loadError = "no generator installed (put maskgit_step.onnx, vq_decoder.onnx and generator.json in " + d + ")";
			return null;
		}
		try {
			instance = new VoxelGenerator(d);
			AibuilderMod.LOGGER.info("[AIBuilder] Voxel generator loaded from {} ({}^3 grid, {} codes, stair bias {})", d, instance.grid, instance.codebook,
					instance.decoderBias ? "supported" : "not supported by this decoder");
		} catch (Throwable t) { // also UnsatisfiedLinkError from the native library
			loadError = "the voxel generator failed to load: " + t;
			AibuilderMod.LOGGER.error("[AIBuilder] Voxel generator failed to load", t);
		}
		return instance;
	}

	/** Forget the loaded model (after /aibuild reload or new files). */
	public static synchronized void reset() {
		if (instance != null) {
			try {
				instance.step.close();
				instance.decoder.close();
			} catch (OrtException ignored) {
			}
		}
		instance = null;
		loadError = null;
		CACHE.clear();
	}

	// ------------------------------------------------------------------ conditioning

	/** Hashed bag of words, like text_tokens in misc/train/voxel/data.py: prompt words, then extra words, unique, 0 = padding. */
	public long[] textTokens(String prompt, List<String> extra) {
		List<String> words = new ArrayList<>();
		Matcher m = WORD.matcher(prompt.toLowerCase(Locale.ROOT));
		while (m.find())
			words.add(m.group());
		for (String w : extra)
			words.add(w.toLowerCase(Locale.ROOT));
		long[] ids = new long[textTokens];
		Set<String> seen = new HashSet<>();
		int n = 0;
		for (String w : words) {
			if (n == textTokens)
				break;
			if (!seen.add(w))
				continue;
			CRC32 c = new CRC32();
			c.update(w.getBytes(StandardCharsets.UTF_8));
			ids[n++] = 1 + c.getValue() % (textBuckets - 1);
		}
		return ids;
	}

	/** generator.json carries one prompt hashed by Python; refuse to run if Java hashes it differently. */
	private void checkHash(JsonObject meta) throws IOException {
		if (!meta.has("hash_check"))
			return;
		JsonObject hc = meta.getAsJsonObject("hash_check");
		long[] got = textTokens(hc.get("prompt").getAsString(), strings(hc.getAsJsonArray("extra")));
		JsonArray want = hc.getAsJsonArray("tokens");
		for (int i = 0; i < want.size(); i++)
			if (want.get(i).getAsLong() != got[i])
				throw new IOException("text hashing differs from the Python side at token " + i);
	}

	// ------------------------------------------------------------------ generation

	/** Generates (or returns the cached result for) one request. Blocking: about 3 s on the CPU with the full-size model. */
	public Grid generate(Request r) throws OrtException {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		String key = r.key() + "|t" + cfg.generatorTemperature + "|g" + cfg.generatorGuidance + "|b" + cfg.generatorStairBias;
		Grid cached = CACHE.get(key);
		if (cached != null)
			return cached;
		long t0 = System.nanoTime();
		long[] codes = sampleCodes(textTokens(r.prompt(), r.words()), new long[]{clamp(r.sx()), clamp(r.sy()), clamp(r.sz())}, r.seed(),
				cfg.generatorSteps > 0 ? cfg.generatorSteps : decodeSteps, cfg.generatorGuidance, cfg.generatorTemperature);
		Grid g = decode(codes, cfg.generatorStairBias);
		AibuilderMod.LOGGER.info("[AIBuilder] Generated \"{}\" {}x{}x{} seed {} in {} ms", r.prompt(), r.sx(), r.sy(), r.sz(), r.seed(), (System.nanoTime() - t0) / 1_000_000);
		CACHE.put(key, g);
		return g;
	}

	private long clamp(int v) {
		return Math.max(1, Math.min(grid, v));
	}

	/** Iterative parallel decoding with classifier-free guidance; cosine schedule for how many positions stay masked. */
	private long[] sampleCodes(long[] text, long[] size, long seed, int steps, double guidance, double temperature) throws OrtException {
		int L = side * side * side, K = codebook;
		long[] ids = new long[L];
		Arrays.fill(ids, maskId);
		Random rnd = new Random(seed);
		double[] p = new double[K];
		double[] conf = new double[L];
		long[] sample = new long[L];
		for (int s = 0; s < steps; s++) {
			// batch of two: row 0 conditioned, row 1 with conditioning dropped
			long[] idsB = new long[2 * L], textB = new long[2 * text.length], sizeB = new long[6];
			System.arraycopy(ids, 0, idsB, 0, L);
			System.arraycopy(ids, 0, idsB, L, L);
			System.arraycopy(text, 0, textB, 0, text.length);
			System.arraycopy(text, 0, textB, text.length, text.length);
			System.arraycopy(size, 0, sizeB, 0, 3);
			System.arraycopy(size, 0, sizeB, 3, 3);
			float[] logits;
			try (OnnxTensor tIds = OnnxTensor.createTensor(env, LongBuffer.wrap(idsB), new long[]{2, L});
				 OnnxTensor tText = OnnxTensor.createTensor(env, LongBuffer.wrap(textB), new long[]{2, text.length});
				 OnnxTensor tSize = OnnxTensor.createTensor(env, LongBuffer.wrap(sizeB), new long[]{2, 3});
				 OnnxTensor tDrop = OnnxTensor.createTensor(env, FloatBuffer.wrap(new float[]{0f, guidance > 0 ? 1f : 0f}), new long[]{2});
				 OrtSession.Result res = step.run(Map.of("ids", tIds, "text", tText, "size", tSize, "cond_drop", tDrop))) {
				FloatBuffer fb = ((OnnxTensor) res.get(0)).getFloatBuffer();
				logits = new float[fb.remaining()];
				fb.get(logits);
			}
			double temp = Math.max(temperature, 1e-4);
			for (int i = 0; i < L; i++) {
				int c = i * K, u = (L + i) * K;
				double max = Double.NEGATIVE_INFINITY;
				for (int k = 0; k < K; k++) {
					double v = logits[c + k];
					if (guidance > 0)
						v = logits[u + k] + (1 + guidance) * (logits[c + k] - logits[u + k]);
					p[k] = v / temp;
					max = Math.max(max, p[k]);
				}
				double sum = 0;
				for (int k = 0; k < K; k++) {
					p[k] = Math.exp(p[k] - max);
					sum += p[k];
				}
				double r = rnd.nextDouble() * sum, acc = 0;
				int pick = K - 1;
				for (int k = 0; k < K; k++) {
					acc += p[k];
					if (acc >= r) {
						pick = k;
						break;
					}
				}
				sample[i] = pick;
				conf[i] = ids[i] == maskId ? p[pick] / sum : Double.POSITIVE_INFINITY;
			}
			int keepMasked = (int) (L * Math.cos(Math.PI / 2 * (s + 1) / steps));
			for (int i = 0; i < L; i++)
				if (ids[i] == maskId)
					ids[i] = sample[i];
			if (keepMasked > 0) {
				Integer[] order = new Integer[L];
				for (int i = 0; i < L; i++)
					order[i] = i;
				Arrays.sort(order, Comparator.comparingDouble(i -> conf[i]));
				for (int j = 0; j < keepMasked; j++)
					ids[order[j]] = maskId;
			}
		}
		return ids;
	}

	/** @param stairBias subtracted from the STAIRS and SLAB shape logits before argmax (only with a decoder that has "shape_bias") */
	private Grid decode(long[] codes, double stairBias) throws OrtException {
		int G = grid, n = G * G * G;
		byte[] shape = new byte[n], slot = new byte[n];
		short[] orient = new short[n];
		float[] bias = new float[shapes.size()];
		if (stairsId >= 0)
			bias[stairsId] = (float) -stairBias;
		if (slabId >= 0)
			bias[slabId] = (float) -stairBias;
		try (OnnxTensor t = OnnxTensor.createTensor(env, LongBuffer.wrap(codes), new long[]{1, side, side, side});
			 OnnxTensor tb = OnnxTensor.createTensor(env, FloatBuffer.wrap(bias), new long[]{bias.length});
			 OrtSession.Result res = decoder.run(decoderBias ? Map.of("codes", t, "shape_bias", tb) : Map.of("codes", t))) {
			LongBuffer s = ((OnnxTensor) res.get(0)).getLongBuffer();
			LongBuffer o = ((OnnxTensor) res.get(1)).getLongBuffer();
			LongBuffer l = ((OnnxTensor) res.get(2)).getLongBuffer();
			for (int i = 0; i < n; i++) {
				shape[i] = (byte) s.get(i);
				orient[i] = (short) o.get(i);
				slot[i] = (byte) l.get(i);
			}
		}
		return new Grid(G, shape, orient, slot);
	}

	// ------------------------------------------------------------------ plan JSON hooks

	/**
	 * Runs every "generate" op of a plan answer now, so the cache is warm when the plan is parsed on the server thread.
	 * Call from the model-response thread. Never throws; problems are reported again by the parser.
	 */
	public static void warm(String answer) {
		try {
			if (!answer.contains("\"generate\"") && !answer.contains("\"compose\""))
				return;
			String json = answer.substring(answer.indexOf('{'), answer.lastIndexOf('}') + 1);
			JsonElement root = JsonParser.parseString(json);
			if (!root.isJsonObject() || !root.getAsJsonObject().has("ops"))
				return;
			VoxelGenerator g = get();
			if (g == null)
				return;
			for (JsonElement e : root.getAsJsonObject().getAsJsonArray("ops"))
				if (e.isJsonObject() && "generate".equals(str(e.getAsJsonObject(), "op")))
					g.generate(request(e.getAsJsonObject()));
				else if (e.isJsonObject() && "compose".equals(str(e.getAsJsonObject(), "op")))
					ComposedBuild.warm(e.getAsJsonObject());
		} catch (Exception e) {
			AibuilderMod.LOGGER.debug("[AIBuilder] generate warm-up skipped: {}", e.toString());
		}
	}

	/** {"op":"generate","prompt":"...","size":[x,y,z],"tags":[...],"seed":n} -> request. */
	public static Request request(JsonObject op) {
		String prompt = str(op, "prompt");
		if (prompt.isBlank())
			throw new IllegalArgumentException("\"generate\" needs a \"prompt\"");
		if (!op.has("size") || !op.get("size").isJsonArray() || op.getAsJsonArray("size").size() != 3)
			throw new IllegalArgumentException("\"generate\" needs \"size\": [x, y, z]");
		JsonArray s = op.getAsJsonArray("size");
		List<String> words = op.has("tags") && op.get("tags").isJsonArray() ? strings(op.getAsJsonArray("tags")) : List.of();
		long seed = op.has("seed") ? op.get("seed").getAsLong() : 1000;
		return new Request(prompt, words, s.get(0).getAsInt(), s.get(1).getAsInt(), s.get(2).getAsInt(), seed);
	}

	private static String str(JsonObject o, String k) {
		return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
	}

	private static List<String> strings(@Nullable JsonArray a) {
		List<String> out = new ArrayList<>();
		if (a != null)
			a.forEach(e -> out.add(e.getAsString()));
		return out;
	}
}
