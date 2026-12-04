package com.yanivian.workshop.server.stream;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Mailboxes a linked headset uses to reach its Minecraft server (minecraft-workshop#355).
 *
 * <p>A server polls its mailbox with short HTTP requests instead of keeping a WebSocket open, so no Cloud Run
 * instance is billed around the clock. Nothing is stored about servers: a lobby's id L is the first 32 hex characters
 * of sha256(T) for the server's secret T, so only the holder of T can read the requests left for L, and headsets
 * (which know L) can't. A pairing code is owned by the first secret that reads it, for {@link #PAIR_TTL_MS}.
 *
 * <p>Requests are opaque text (JSON from the headset), at most {@link #MAX_REQUEST_BYTES}, kept for
 * {@link #REQUEST_TTL_MS}, at most {@link #MAX_WAITING} per mailbox (the oldest dropped). All in memory: a restart
 * loses waiting requests, and the headset retries.
 */
public class LobbyMailboxService {
    public static final int MAX_REQUEST_BYTES = 4096;
    public static final int MAX_WAITING = 20;
    public static final long REQUEST_TTL_MS = 60_000;
    public static final long PAIR_TTL_MS = 5 * 60_000;

    /** The outcome of a call, as an HTTP status. */
    public enum Result {
        OK(200), BAD_REQUEST(400), FORBIDDEN(403), TOO_LARGE(413);
        public final int status;
        Result(int status) { this.status = status; }
    }

    private record Waiting(String body, long at) {}

    private static final class Box {
        final Deque<Waiting> waiting = new ArrayDeque<>();
        /** For a pairing code: sha256 of the secret that claimed it, and when. */
        String owner;
        long claimedAt;
    }

    private final Map<String, Box> lobbies = new ConcurrentHashMap<>();
    private final Map<String, Box> pairs = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public LobbyMailboxService() {
        this(System::currentTimeMillis);
    }

    public LobbyMailboxService(LongSupplier clock) {
        this.clock = clock;
    }

    /** The lobby id for a server secret: the first 32 hex characters of its sha256. */
    public static String lobbyId(String secret) {
        return sha256(secret).substring(0, 32);
    }

    /** A headset leaves a request for the server behind lobby L. */
    public Result postLobby(String lobby, String body) {
        if (!validLobby(lobby)) return Result.BAD_REQUEST;
        return post(lobbies.computeIfAbsent(lobby, k -> new Box()), body);
    }

    /** The server takes its waiting requests; forbidden unless the secret is L's. */
    public Result takeLobby(String lobby, String secret, List<String> out) {
        if (!validLobby(lobby)) return Result.BAD_REQUEST;
        if (secret == null || !lobbyId(secret).equals(lobby)) return Result.FORBIDDEN;
        Box box = lobbies.get(lobby);
        if (box != null) drain(box, out);
        return Result.OK;
    }

    /** A headset leaves a pairing request under a 6-digit code. */
    public Result postPair(String code, String body) {
        if (!validCode(code)) return Result.BAD_REQUEST;
        return post(pairs.computeIfAbsent(code, k -> new Box()), body);
    }

    /**
     * The server takes the requests left under a code it showed its player. The first secret to read a code owns it
     * until {@link #PAIR_TTL_MS} after that; another secret is forbidden meanwhile.
     */
    public Result takePair(String code, String secret, List<String> out) {
        if (!validCode(code)) return Result.BAD_REQUEST;
        if (secret == null || secret.isEmpty()) return Result.FORBIDDEN;
        String who = sha256(secret);
        long now = clock.getAsLong();
        Box box = pairs.computeIfAbsent(code, k -> new Box());
        synchronized (box) {
            if (box.owner == null || now - box.claimedAt > PAIR_TTL_MS) {
                if (box.owner != null) box.waiting.clear(); // a stale claim: what was left was for someone else
                box.owner = who;
                box.claimedAt = now;
            } else if (!box.owner.equals(who)) {
                return Result.FORBIDDEN;
            }
        }
        drain(box, out);
        return Result.OK;
    }

    /** Drops expired requests and claims, and empty mailboxes. */
    public void prune() {
        long now = clock.getAsLong();
        lobbies.entrySet().removeIf(e -> {
            synchronized (e.getValue()) {
                expire(e.getValue(), now);
                return e.getValue().waiting.isEmpty();
            }
        });
        pairs.entrySet().removeIf(e -> {
            synchronized (e.getValue()) {
                expire(e.getValue(), now);
                boolean claimed = e.getValue().owner != null && now - e.getValue().claimedAt <= PAIR_TTL_MS;
                return e.getValue().waiting.isEmpty() && !claimed;
            }
        });
    }

    int mailboxCount() {
        return lobbies.size() + pairs.size();
    }

    private Result post(Box box, String body) {
        if (body == null || body.isEmpty()) return Result.BAD_REQUEST;
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_REQUEST_BYTES) return Result.TOO_LARGE;
        long now = clock.getAsLong();
        synchronized (box) {
            expire(box, now);
            while (box.waiting.size() >= MAX_WAITING) box.waiting.removeFirst();
            box.waiting.addLast(new Waiting(body, now));
        }
        return Result.OK;
    }

    private void drain(Box box, List<String> out) {
        long now = clock.getAsLong();
        synchronized (box) {
            expire(box, now);
            List<String> taken = new ArrayList<>(box.waiting.size());
            for (Waiting w : box.waiting) taken.add(w.body());
            box.waiting.clear();
            out.addAll(taken);
        }
    }

    private static void expire(Box box, long now) {
        while (!box.waiting.isEmpty() && now - box.waiting.peekFirst().at() > REQUEST_TTL_MS) box.waiting.removeFirst();
    }

    static boolean validLobby(String lobby) {
        return lobby != null && lobby.matches("[0-9a-f]{32}");
    }

    static boolean validCode(String code) {
        return code != null && code.matches("[0-9]{6}");
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
