package com.yanivian.workshop.server.stream;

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

/**
 * Issue #1: the relay dropped broadcasters whose first baseline exceeded Jetty/Javalin's 64 KiB default
 * ("Text message too large: (actual) 69,592 > (configured max text message size) 65,536").
 */
public class LargeMessageRelayTest {

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    /** Collects one complete (possibly fragmented) text message. */
    private static final class Collector implements WebSocket.Listener {
        final CompletableFuture<String> message = new CompletableFuture<>();
        final CompletableFuture<String> closed = new CompletableFuture<>();
        private final StringBuilder buf = new StringBuilder();

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) message.complete(buf.toString());
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            closed.complete(code + " " + reason);
            return null;
        }
    }

    @Test
    public void relaysA70KbBaselineFromBroadcasterToViewer() throws Exception {
        int port = freePort();
        Javalin server = new WorkshopServerApplication(new SampleBuilderEngine()).start(port);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String base = "ws://localhost:" + port + "/ws/stream/7777";

            Collector viewer = new Collector();
            WebSocket viewerWs = http.newWebSocketBuilder().buildAsync(URI.create(base + "?role=viewer"), viewer).get(5, TimeUnit.SECONDS);
            Collector broadcasterEvents = new Collector();
            WebSocket broadcaster = http.newWebSocketBuilder().buildAsync(URI.create(base + "?role=broadcaster"), broadcasterEvents).get(5, TimeUnit.SECONDS);

            // The real size that was rejected live, plus headroom: a baseline with the 48-tall box and distant ring.
            String payload = "{\"type\":\"baseline\",\"voxels\":\"" + "A".repeat(70_000) + "\"}";
            broadcaster.sendText(payload, true).get(5, TimeUnit.SECONDS);

            String received = viewer.message.get(10, TimeUnit.SECONDS);
            assertEquals(payload.length(), received.length(), "viewer gets the whole baseline");
            assertFalse(broadcasterEvents.closed.isDone(), "relay must not drop the broadcaster: " + broadcasterEvents.closed.getNow(""));

            broadcaster.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            viewerWs.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        } finally {
            server.stop();
        }
    }
}
