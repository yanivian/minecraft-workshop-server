package com.yanivian.workshop.server.stream;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LobbyMailboxServiceTest {
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final LobbyMailboxService mail = new LobbyMailboxService(now::get);
    private static final String SECRET = "server-secret-T";
    private static final String LOBBY = LobbyMailboxService.lobbyId(SECRET);

    private List<String> take(String lobby, String secret, LobbyMailboxService.Result expect) {
        List<String> out = new ArrayList<>();
        assertEquals(expect, mail.takeLobby(lobby, secret, out));
        return out;
    }

    @Test
    public void theServerTakesWhatHeadsetsLeft() {
        assertEquals(32, LOBBY.length());
        assertEquals(LobbyMailboxService.Result.OK, mail.postLobby(LOBBY, "{\"type\":\"play\"}"));
        assertEquals(LobbyMailboxService.Result.OK, mail.postLobby(LOBBY, "second"));
        assertEquals(List.of("{\"type\":\"play\"}", "second"), take(LOBBY, SECRET, LobbyMailboxService.Result.OK));
        assertEquals(List.of(), take(LOBBY, SECRET, LobbyMailboxService.Result.OK)); // taken once
    }

    @Test
    public void onlyTheLobbysSecretReadsIt() {
        mail.postLobby(LOBBY, "key inside");
        take(LOBBY, null, LobbyMailboxService.Result.FORBIDDEN);
        take(LOBBY, "a guess", LobbyMailboxService.Result.FORBIDDEN);
        take(LOBBY, LOBBY, LobbyMailboxService.Result.FORBIDDEN); // knowing L isn't knowing T
        assertEquals(List.of("key inside"), take(LOBBY, SECRET, LobbyMailboxService.Result.OK));
    }

    @Test
    public void badIdsAndBodiesAreRefused() {
        assertEquals(LobbyMailboxService.Result.BAD_REQUEST, mail.postLobby("not-hex", "x"));
        assertEquals(LobbyMailboxService.Result.BAD_REQUEST, mail.postLobby(LOBBY, ""));
        assertEquals(LobbyMailboxService.Result.TOO_LARGE, mail.postLobby(LOBBY, "x".repeat(LobbyMailboxService.MAX_REQUEST_BYTES + 1)));
        assertEquals(LobbyMailboxService.Result.BAD_REQUEST, mail.postPair("12345", "x"));
        assertEquals(LobbyMailboxService.Result.BAD_REQUEST, mail.postPair("abcdef", "x"));
    }

    @Test
    public void requestsExpireAndAreCapped() {
        mail.postLobby(LOBBY, "old");
        now.addAndGet(LobbyMailboxService.REQUEST_TTL_MS + 1);
        mail.postLobby(LOBBY, "new");
        assertEquals(List.of("new"), take(LOBBY, SECRET, LobbyMailboxService.Result.OK));
        for (int i = 0; i < LobbyMailboxService.MAX_WAITING + 5; i++) mail.postLobby(LOBBY, "r" + i);
        List<String> got = take(LOBBY, SECRET, LobbyMailboxService.Result.OK);
        assertEquals(LobbyMailboxService.MAX_WAITING, got.size());
        assertEquals("r5", got.get(0)); // the oldest dropped
    }

    @Test
    public void aPairCodeBelongsToTheFirstSecretThatReadsIt() {
        List<String> out = new ArrayList<>();
        assertEquals(LobbyMailboxService.Result.OK, mail.takePair("123456", SECRET, out)); // the server starts waiting
        mail.postPair("123456", "{\"device\":\"Quest 2\"}");
        assertEquals(LobbyMailboxService.Result.FORBIDDEN, mail.takePair("123456", "another server", new ArrayList<>()));
        assertEquals(LobbyMailboxService.Result.OK, mail.takePair("123456", SECRET, out));
        assertEquals(List.of("{\"device\":\"Quest 2\"}"), out);
        // after the claim lapses, another server may use the code, and what was left isn't handed to it
        mail.postPair("123456", "left for the first");
        now.addAndGet(LobbyMailboxService.PAIR_TTL_MS + 1);
        List<String> other = new ArrayList<>();
        assertEquals(LobbyMailboxService.Result.OK, mail.takePair("123456", "another server", other));
        assertTrue(other.isEmpty());
    }

    @Test
    public void pruneDropsEmptyAndExpiredMailboxes() {
        mail.postLobby(LOBBY, "x");
        mail.takePair("654321", SECRET, new ArrayList<>());
        assertEquals(2, mail.mailboxCount());
        now.addAndGet(LobbyMailboxService.PAIR_TTL_MS + 1);
        mail.prune();
        assertEquals(0, mail.mailboxCount());
    }
}
