package com.yanivian.workshop.server.stream;

import com.yanivian.workshop.server.WorkshopServerApplication;
import com.yanivian.workshop.server.builder.SampleBuilderEngine;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** minecraft-workshop#355: the mailbox routes over HTTP, as the headset posts and the plugin polls. */
public class LobbyRoutesTest {

    @Test
    public void aHeadsetsRequestReachesTheServerWithTheSecretOnly() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
        Javalin server = new WorkshopServerApplication(new SampleBuilderEngine()).start(port);
        try {
            HttpClient http = HttpClient.newHttpClient();
            String secret = "plugin-secret";
            String lobby = LobbyMailboxService.lobbyId(secret);
            String url = "http://localhost:" + port + "/api/v1/lobby/" + lobby;
            HttpResponse<String> posted = http.send(HttpRequest.newBuilder(URI.create(url))
                .POST(HttpRequest.BodyPublishers.ofString("{\"type\":\"play\",\"key\":\"k\"}")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, posted.statusCode());

            HttpResponse<String> noSecret = http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, noSecret.statusCode());

            HttpResponse<String> taken = http.send(HttpRequest.newBuilder(URI.create(url)).header("X-Lobby-Secret", secret).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, taken.statusCode());
            assertEquals("{\"requests\":[\"{\\\"type\\\":\\\"play\\\",\\\"key\\\":\\\"k\\\"}\"]}", taken.body());
        } finally {
            server.stop();
        }
    }
}
