package com.yanivian.workshop.server.stream;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.yanivian.workshop.server.WorkshopServerApplication;
import com.yanivian.workshop.server.builder.SampleBuilderEngine;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** #4: a headset's client_stats goes to Cloud Logging as one structured line, bounded, and not to the plugin. */
public class ClientStatsLogTest {

    private static final String STATS = "{\"type\":\"client_stats\",\"window\":10,\"predict\":true,"
        + "\"move\":{\"p50\":74,\"p95\":131,\"server\":27,\"n\":3},\"rtt\":[71,74,131],\"srv\":[25,27]}";

    @Test
    public void aClientStatsBecomesOneStructuredLogLine() {
        assertTrue(ClientStatsLog.isClientStats(STATS));
        String line = ClientStatsLog.toLogLine("2474", STATS);
        assertNotNull(line);
        assertFalse(line.contains("\n"), "one line: Cloud Run reads a JSON line as one entry");
        JsonObject o = JsonParser.parseString(line).getAsJsonObject();
        assertEquals("INFO", o.get("severity").getAsString());
        assertEquals("[XR client] session 2474 move 74ms p95 131 server 27 n=3 predict=on", o.get("message").getAsString());
        assertEquals("2474", o.getAsJsonObject("logging.googleapis.com/labels").get("session").getAsString());
        JsonObject stats = o.getAsJsonObject("clientStats");
        assertEquals(3, stats.getAsJsonArray("rtt").size(), "the raw samples are kept");
        assertEquals(131, stats.getAsJsonArray("rtt").get(2).getAsInt());
        assertFalse(stats.has("type"));
    }

    @Test
    public void onlyNumbersFromTheClientShapeTheText() {
        String sneaky = "{\"type\":\"client_stats\",\"move\":{\"p50\":\"74ms\\nERROR forged\",\"p95\":1},\"predict\":false}";
        JsonObject o = JsonParser.parseString(ClientStatsLog.toLogLine("12/../34", sneaky)).getAsJsonObject();
        assertEquals("[XR client] session 1234 move -1ms p95 1 server -1 n=-1 predict=off", o.get("message").getAsString());
    }

    @Test
    public void tooLargeMalformedOrOtherMessagesAreNotLogged() {
        assertNull(ClientStatsLog.toLogLine("1", "{\"type\":\"client_stats\",\"rtt\":[" + "1,".repeat(9000) + "1]}"));
        assertNull(ClientStatsLog.toLogLine("1", "{\"type\":\"client_stats\""));
        assertNull(ClientStatsLog.toLogLine("1", "[\"client_stats\"]"));
        assertNull(ClientStatsLog.toLogLine("1", "{\"type\":\"client_move\",\"note\":\"client_stats\"}"));
        assertFalse(ClientStatsLog.isClientStats("{\"type\":\"client_move\",\"dx\":0.2}"));
    }

    @Test
    public void atMostOneEveryTwoSecondsPerViewer() {
        assertTrue(ClientStatsLog.allowed(null, 0));
        assertFalse(ClientStatsLog.allowed(10_000L, 10_000 + ClientStatsLog.MIN_INTERVAL_MS - 1));
        assertTrue(ClientStatsLog.allowed(10_000L, 10_000 + ClientStatsLog.MIN_INTERVAL_MS));
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    private static final class Collector implements WebSocket.Listener {
        final CompletableFuture<String> first = new CompletableFuture<>();
        private final StringBuilder buf = new StringBuilder();

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) { first.complete(buf.toString()); buf.setLength(0); }
            ws.request(1);
            return null;
        }
    }

    @Test
    public void theRelayKeepsClientStatsFromThePluginButForwardsMoves() throws Exception {
        int port = freePort();
        Javalin server = new WorkshopServerApplication(new SampleBuilderEngine()).start(port);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String base = "ws://localhost:" + port + "/ws/stream/7778";
            Collector plugin = new Collector();
            WebSocket broadcaster = http.newWebSocketBuilder().buildAsync(URI.create(base + "?role=broadcaster"), plugin).get(5, TimeUnit.SECONDS);
            WebSocket viewer = http.newWebSocketBuilder().buildAsync(URI.create(base + "?role=viewer"), new Collector()).get(5, TimeUnit.SECONDS);

            viewer.sendText(STATS, true).get(5, TimeUnit.SECONDS);
            String move = "{\"type\":\"client_move\",\"sessionId\":\"7778\",\"dx\":0.200,\"seq\":1}";
            viewer.sendText(move, true).get(5, TimeUnit.SECONDS);

            assertEquals(move, plugin.first.get(10, TimeUnit.SECONDS), "the plugin's first message is the move, not the stats");

            viewer.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            broadcaster.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        } finally {
            server.stop();
        }
    }
}
