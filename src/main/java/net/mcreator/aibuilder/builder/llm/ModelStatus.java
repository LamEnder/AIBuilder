package net.mcreator.aibuilder.builder.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import net.mcreator.aibuilder.AibuilderMod;
import net.mcreator.aibuilder.builder.AIBuilderConfig;
import net.mcreator.aibuilder.builder.BuilderManager;
import net.mcreator.aibuilder.builder.bench.BenchmarkHarness;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Whether Jen's model server is reachable, checked in the background with a cheap GET /models every
 * modelCheckSeconds, and also updated by every real model call. While it is OFFLINE, Jen falls back to
 * quick answers and idle activities ({@link #fallbackActive()}) instead of waiting for timeouts.
 */
public final class ModelStatus {
	public enum State {
		UNKNOWN, ONLINE, OFFLINE
	}

	private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).version(HttpClient.Version.HTTP_1_1).build();
	private static volatile State state = State.UNKNOWN;
	private static volatile boolean checking;
	private static volatile String reason = "";
	private static int ticks;

	private ModelStatus() {
	}

	public static State state() {
		return state;
	}

	/** Offline fallback is on, the model is known to be unreachable, and no measurement run is going on. */
	public static boolean fallbackActive() {
		return state == State.OFFLINE && AIBuilderConfig.get().offlineFallback && !BenchmarkHarness.running();
	}

	public static String describe() {
		return switch (state) {
			case ONLINE -> "model online";
			case OFFLINE -> "model offline (" + reason + ")";
			case UNKNOWN -> "model not checked yet";
		};
	}

	/** Called every server tick. */
	public static void tick(MinecraftServer server) {
		AIBuilderConfig cfg = AIBuilderConfig.get();
		if (!cfg.offlineFallback)
			return;
		if (++ticks >= Math.max(5, cfg.modelCheckSeconds) * 20) {
			ticks = 0;
			check(server);
		}
	}

	/** Checks the server now (async; the result is applied on the server thread). */
	public static void check(MinecraftServer server) {
		if (checking)
			return;
		checking = true;
		AIBuilderConfig cfg = AIBuilderConfig.get();
		String base = cfg.baseUrl.replaceAll("/+$", "");
		HttpRequest.Builder req;
		try {
			req = HttpRequest.newBuilder(URI.create(base + "/models")).timeout(Duration.ofSeconds(5)).GET();
		} catch (IllegalArgumentException e) {
			checking = false;
			server.execute(() -> set(server, State.OFFLINE, "bad baseUrl"));
			return;
		}
		if (cfg.apiKey != null && !cfg.apiKey.isBlank())
			req.header("Authorization", "Bearer " + cfg.apiKey.trim());
		cfg.extraHeaders.forEach(req::header);
		String wanted = cfg.model == null ? "" : cfg.model.trim();
		HTTP.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).whenComplete((resp, err) -> {
			State s;
			String why;
			if (err != null) {
				s = State.OFFLINE;
				why = "server not reachable";
			} else if (resp.statusCode() / 100 != 2) {
				s = State.OFFLINE;
				why = "HTTP " + resp.statusCode();
			} else if (!hasModel(resp.body(), wanted)) {
				s = State.OFFLINE;
				why = wanted.isEmpty() ? "no model loaded" : wanted + " not available";
			} else {
				s = State.ONLINE;
				why = "";
				ContextWindow.refresh(); // the loaded context length can change when the model is reloaded
			}
			checking = false;
			server.execute(() -> set(server, s, why));
		});
	}

	private static boolean hasModel(String body, String wanted) {
		try {
			JsonArray data = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("data");
			if (data == null)
				return false;
			for (JsonElement e : data) {
				String id = e.getAsJsonObject().get("id").getAsString();
				if (id.toLowerCase().contains("embed"))
					continue;
				if (wanted.isEmpty() || id.equals(wanted))
					return true;
			}
		} catch (Exception ignored) {
		}
		return false;
	}

	/** A real model call answered: the server is up. */
	public static void reportSuccess(MinecraftServer server) {
		if (state != State.ONLINE)
			set(server, State.ONLINE, "");
	}

	/** A real model call failed: if the server itself is unreachable, switch to offline at once. Call on the server thread. */
	public static void reportFailure(MinecraftServer server, Throwable cause) {
		String msg = String.valueOf(cause.getMessage());
		boolean unreachable = cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException
				|| (cause instanceof java.io.IOException && !(cause instanceof HttpTimeoutException))
				|| msg.startsWith("No model is loaded") || msg.contains("Model unloaded");
		if (unreachable)
			set(server, State.OFFLINE, msg.startsWith("No model") || msg.contains("unloaded") ? "no model loaded" : "server not reachable");
	}

	private static void set(MinecraftServer server, State s, String why) {
		State old = state;
		state = s;
		reason = why;
		if (old == s)
			return;
		AibuilderMod.LOGGER.info("[AIBuilder] Model status: {} -> {}{}", old, s, why.isEmpty() ? "" : " (" + why + ")");
		if (!AIBuilderConfig.get().offlineFallback || BenchmarkHarness.running())
			return;
		String msg = s == State.OFFLINE ? "I can't reach my model (" + why + "). Until it's back I'll keep you company and tidy up, and simple commands still work."
				: old == State.OFFLINE ? "My model is back. I can design builds again!" : null;
		if (msg == null)
			return;
		for (ServerPlayer p : server.getPlayerList().getPlayers())
			if (BuilderManager.findOwnedJen(p) != null)
				BuilderManager.say(p, msg);
	}
}
