package net.mcreator.aibuilder.builder.bench;

import com.google.gson.JsonObject;

import net.mcreator.aibuilder.builder.llm.LlmClient;

import org.jspecify.annotations.Nullable;

import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Measurement record of one benchmark run (bench v2, the planner pipeline), filled in by TalkManager, BuildRouter and
 * BuilderManager as the run goes (one trace per run, attached to Jen's session). Only observes: nothing in here changes
 * what Jen does.
 */
public final class RunTrace {
	public final String runId;
	public final long startNanos = System.nanoTime();

	/** Error category -> count. */
	public final Map<String, Integer> errorTypes = new LinkedHashMap<>();

	public int calls;
	public long latencyMs;
	/** Latency of the planner call (the first talk call of the run); -1 if there was none. */
	public long plannerLatencyMs = -1;
	/** Sums of reported tokens; -1 once any call did not report usage. */
	public long tokensIn, tokensOut;
	public final List<String> modelsReported = new ArrayList<>();
	public final List<String> logFiles = new ArrayList<>();
	private LlmClient.@Nullable Completion lastCall;

	/** The planner's answer: valid JSON of the reply schema, its action, and its spec (null if none). */
	public @Nullable Boolean plannerValid;
	public @Nullable String actionPred;
	public @Nullable String specJson;
	/** Where the request went: library, redstone, generator, unsupported, no_generator, no_spec, no_build, ... */
	public @Nullable String route;
	/** Time the generator or compiler took to make the plan, ms; -1 if not run. */
	public long generateMs = -1;
	/** Validity of the computed plan (null when no plan was made) and its problems. */
	public @Nullable Boolean planValid;
	public @Nullable String problems;
	/** Seconds from the start of the run until Jen started placing blocks; -1 if she never did. */
	public double timeToBuildS = -1;

	public boolean buildCompleted;
	public int blocksPlaced = -1;
	public @Nullable Boolean selfTestsPassed;
	public long selfTestsPassedCount = -1, selfTestsTotal = -1;

	/** Why the run ended without a normal result: timeout, empty_answer, infrastructure, run_timeout, harness. */
	public @Nullable String failure;
	/** Infrastructure failures (server down, connection lost) are flagged and the run is repeated once. */
	public boolean infrastructureFailure;
	public @Nullable String failureDetail;
	/** JSON of the plan that was built. */
	public @Nullable String finalPlanJson;

	public RunTrace(String runId) {
		this.runId = runId;
	}

	// ------------------------------------------------------------------ hooks called from BuilderManager

	public void call(LlmClient.Completion c) {
		calls++;
		latencyMs += c.latencyMs();
		tokensIn = c.tokensIn() < 0 || tokensIn < 0 ? -1 : tokensIn + c.tokensIn();
		tokensOut = c.tokensOut() < 0 || tokensOut < 0 ? -1 : tokensOut + c.tokensOut();
		if (!modelsReported.contains(c.model()))
			modelsReported.add(c.model());
		if (c.logFile() != null)
			logFiles.add(c.logFile());
		lastCall = c;
	}

	public void callFailed(Throwable cause) {
		calls++;
		failureDetail = cause.getClass().getSimpleName() + ": " + cause.getMessage();
		if (cause instanceof LlmClient.EmptyAnswerException) {
			failure = "empty_answer";
		} else if (isContextOverflow(cause.getMessage())) {
			// prompt + answer did not fit the loaded context length: a failure of the run under this setup,
			// not flagged, because repeating it with the same context length fails the same way
			failure = "context_overflow";
			countError("context_overflow");
		} else if (cause instanceof HttpTimeoutException && !(cause instanceof HttpConnectTimeoutException)) {
			failure = "timeout"; // the model took too long: a failure of the run, kept in the data
		} else if (cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException || cause instanceof java.io.IOException
				|| String.valueOf(cause.getMessage()).matches("(?s)HTTP 5\\d\\d.*") || String.valueOf(cause.getMessage()).startsWith("No model is loaded")) {
			failure = "infrastructure";
			infrastructureFailure = true;
		} else {
			failure = "model_error";
		}
	}

	/**
	 * The server refused or stopped because the request no longer fits the model's context window.
	 * LM Studio: "Context size has been exceeded." (sent as HTTP 400 wrapping a 500). OpenAI-style servers:
	 * "context_length_exceeded" / "maximum context length".
	 */
	public static boolean isContextOverflow(@Nullable String message) {
		if (message == null)
			return false;
		String m = message.toLowerCase(Locale.ROOT);
		return m.contains("context size has been exceeded") || m.contains("context_length_exceeded") || m.contains("maximum context length")
				|| m.contains("exceeds the context") || m.contains("context window") && m.contains("exceed");
	}

	/** The planner (talk) call answered. */
	public void planner(boolean formatValid, String action, @Nullable JsonObject spec) {
		if (plannerValid == null) {
			plannerValid = formatValid;
			actionPred = action;
			specJson = spec == null ? null : spec.toString();
			if (lastCall != null)
				plannerLatencyMs = lastCall.latencyMs();
		}
		if (!formatValid)
			countError("format_invalid");
	}

	/** The planner answered "build" without a spec, so Java read one from the prompt; later routes get the prefix "spec_from_prompt/". */
	private boolean specFromPrompt;

	public void specFromPrompt(JsonObject spec) {
		specFromPrompt = true;
	}

	public void route(String r) {
		route = specFromPrompt ? "spec_from_prompt/" + r : r;
	}

	public void generated(long ms) {
		generateMs = ms;
	}

	public void planValid(String json) {
		planValid = true;
		finalPlanJson = json;
	}

	public void planInvalid(List<String> problems) {
		planValid = false;
		this.problems = String.join(" | ", problems);
		for (String p : problems)
			countError(classify(p));
	}

	public void buildStarted() {
		timeToBuildS = wallSeconds();
	}

	public void buildFinished(int placed) {
		buildCompleted = true;
		blocksPlaced = placed;
	}

	public void tests(long passed, long total, List<String> failures) {
		selfTestsPassedCount = passed;
		selfTestsTotal = total;
		selfTestsPassed = passed == total;
		for (int i = 0; i < failures.size(); i++)
			countError("test_failed");
	}

	public void countError(String type) {
		errorTypes.merge(type, 1, Integer::sum);
	}

	// ------------------------------------------------------------------ derived values

	public String errorTypesString() {
		StringBuilder sb = new StringBuilder();
		errorTypes.forEach((k, v) -> sb.append(sb.isEmpty() ? "" : ";").append(k).append(':').append(v));
		return sb.toString();
	}

	public double wallSeconds() {
		return (System.nanoTime() - startNanos) / 1e9;
	}

	/**
	 * Maps one validation problem of a computed plan to an error category.
	 * Categories: unknown_block, invalid_state, palette_error, missing_support, size_limit, op_error, test_spec_error, other.
	 */
	public static String classify(String problem) {
		String p = problem.toLowerCase(Locale.ROOT);
		if (p.contains("unknown block") || p.contains("unknown block type"))
			return "unknown_block";
		if (p.contains("property") || p.contains("does not accept") || p.contains("unknown value") || p.contains("expected value"))
			return "invalid_state";
		if (p.contains("not a palette key"))
			return "palette_error";
		if (p.contains("solid block") || p.contains("must hang on") || p.contains("must be attached"))
			return "missing_support";
		if (p.contains("too big") || p.contains("but the limit is"))
			return "size_limit";
		if (p.startsWith("tests[") || p.startsWith("test \""))
			return "test_spec_error";
		if (p.startsWith("ops[") || p.contains("no \"ops\"") || p.contains("unknown op") || p.contains("library module"))
			return "op_error";
		return "other";
	}
}
