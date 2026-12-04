package com.yanivian.workshop.server.stream;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;

/**
 * A headset's {@code client_stats} message (minecraft-workshop-server#4, headset#168): every 10 s while walking, the
 * move round trip's summary and its raw samples. The relay writes it to Cloud Logging as one structured line on
 * stdout (Cloud Run stores a JSON line as jsonPayload, its {@code message} as the text and {@code severity} as the
 * level) and doesn't forward it: the plugin has no use for it. The client is untrusted, so its size and rate are
 * bounded and only numbers from it go into the log's text.
 */
public final class ClientStatsLog {

    /** Larger messages are dropped: about ten times what a 10 s window of walking needs. */
    public static final int MAX_BYTES = 16 * 1024;
    /** At most one logged per viewer in this long, ms (the headset sends one per 10 s). */
    public static final long MIN_INTERVAL_MS = 2000;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create(); // "n=3" in the log, not an escaped "="

    private ClientStatsLog() {}

    /** Whether a viewer's message is a client_stats (a cheap test; {@link #toLogLine} checks properly). */
    public static boolean isClientStats(String message) {
        return message != null && message.contains("\"client_stats\"");
    }

    /** Whether one more may be logged, the last one having been logged at {@code lastMs} (null: none yet). */
    public static boolean allowed(Long lastMs, long nowMs) {
        return lastMs == null || nowMs - lastMs >= MIN_INTERVAL_MS;
    }

    /**
     * The structured log line for a client_stats message from a viewer of {@code sessionId}, or null when it is too
     * large, not JSON, or not a client_stats.
     */
    public static String toLogLine(String sessionId, String message) {
        if (message == null || message.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) return null;
        JsonObject stats;
        try {
            JsonElement parsed = JsonParser.parseString(message);
            if (!parsed.isJsonObject()) return null;
            stats = parsed.getAsJsonObject();
        } catch (RuntimeException e) {
            return null;
        }
        if (!"client_stats".equals(string(stats, "type"))) return null;

        String session = sessionId == null ? "" : sessionId.replaceAll("[^A-Za-z0-9_-]", "");
        if (session.length() > 32) session = session.substring(0, 32);

        StringBuilder text = new StringBuilder("[XR client] session ").append(session);
        JsonObject move = stats.has("move") && stats.get("move").isJsonObject() ? stats.getAsJsonObject("move") : null;
        if (move != null) {
            text.append(" move ").append(number(move, "p50")).append("ms")
                .append(" p95 ").append(number(move, "p95"))
                .append(" server ").append(number(move, "server"))
                .append(" n=").append(number(move, "n"));
        }
        if (stats.has("predict") && stats.get("predict").isJsonPrimitive()) {
            text.append(" predict=").append(stats.get("predict").getAsBoolean() ? "on" : "off");
        }

        JsonObject line = new JsonObject();
        line.addProperty("severity", "INFO");
        line.addProperty("message", text.toString());
        JsonObject labels = new JsonObject();
        labels.addProperty("session", session);
        line.add("logging.googleapis.com/labels", labels);
        stats.remove("type");
        line.add("clientStats", stats);
        return GSON.toJson(line);
    }

    private static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    /** A whole number from the client, or -1: never its text, so nothing it sends shapes the log's message. */
    private static long number(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return -1;
        return Math.round(e.getAsDouble());
    }
}
