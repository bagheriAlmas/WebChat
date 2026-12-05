package io.github.bagherialmas.webchat.presence;

import io.github.bagherialmas.webchat.auth.AuthenticationService;
import io.github.bagherialmas.webchat.common.ApiFailure;
import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.TextMessage;

@Service
public class PresenceRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(PresenceRegistry.class);
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    private final Map<Long, Integer> online = new ConcurrentHashMap<>();
    private final Object[] locks = new Object[64];
    private final AuthenticationService auth;
    private final ApplicationEventPublisher events;
    private final JdbcClient jdbc;
    private final long inactivityNanos;
    private final int perUserLimit;
    private final int connectionLimit;

    PresenceRegistry(AuthenticationService auth, ApplicationEventPublisher events, JdbcClient jdbc,
                     @Value("${webchat.websocket.inactivity-seconds:35}") long inactivity,
                     @Value("${webchat.websocket.per-user-limit:5}") int perUserLimit,
                     @Value("${webchat.websocket.connection-limit:1000}") int connectionLimit) {
        this.auth = auth;
        this.events = events;
        this.jdbc = jdbc;
        this.inactivityNanos = TimeUnit.SECONDS.toNanos(inactivity);
        this.perUserLimit = perUserLimit;
        this.connectionLimit = connectionLimit;
        java.util.Arrays.setAll(locks, ignored -> new Object());
    }

    public synchronized boolean transport(WebSocketSession session) {
        if (connections.size() >= connectionLimit) return false;
        connections.put(session.getId(), new Connection(session, new AtomicLong(System.nanoTime())));
        return true;
    }

    public void activity(String id) {
        Connection connection = connections.get(id);
        if (connection != null) connection.lastActivity.set(System.nanoTime());
    }

    public void activate(String id, Jwt jwt) {
        Connection connection = connections.get(id);
        if (connection == null) throw ApiFailure.unauthorized();
        long user = AuthenticationService.userId(jwt);
        synchronized (lock(user)) {
            synchronized (connection) {
                if (connections.get(id) != connection || connection.jwt != null) throw ApiFailure.unauthorized();
                int count = online.getOrDefault(user, 0);
                if (count >= perUserLimit) throw new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "CONNECTION_LIMIT");
                connection.jwt = jwt;
                online.put(user, count + 1);
                if (count == 0) events.publishEvent(new Transition(user, new State(true, null)));
            }
        }
    }

    public void disconnect(String id) {
        Connection connection = connections.remove(id);
        if (connection == null) return;
        Jwt jwt;
        synchronized (connection) {
            jwt = connection.jwt;
        }
        if (jwt == null) return;
        long user = AuthenticationService.userId(jwt);
        synchronized (lock(user)) {
            Integer count = online.computeIfPresent(user, (key, previous) -> previous == 1 ? null : previous - 1);
            if (count == null) {
                OffsetDateTime seen = jdbc.sql("""
                        UPDATE users SET last_seen_at = CURRENT_TIMESTAMP WHERE id = ? RETURNING last_seen_at
                        """).param(user).query(OffsetDateTime.class).single();
                events.publishEvent(new Transition(user, new State(false, seen)));
            }
            events.publishEvent(new Disconnected(user, id));
        }
    }

    public void reject(String id) {
        if (id == null) return;
        Connection connection = connections.get(id);
        if (connection == null) return;
        try {
            connection.session.sendMessage(new TextMessage("ERROR\nmessage:STOMP_REQUEST_REJECTED\n\n\0"));
        } catch (IOException failure) {
            LOG.debug("websocket_reject_send_failed connectionId={}", id);
        } finally {
            close(id, CloseStatus.POLICY_VIOLATION);
        }
    }

    public void close(String id, CloseStatus status) {
        Connection connection = connections.get(id);
        if (connection == null) return;
        try {
            connection.session.close(status);
        } catch (IOException failure) {
            LOG.warn("websocket_close_failed connectionId={}", id);
        } finally {
            disconnect(id);
        }
    }

    boolean canReceive(String id) {
        if (id == null) return false;
        Connection connection = connections.get(id);
        Jwt jwt = connection == null ? null : connection.jwt;
        return jwt != null && !connection.revoked && jwt.getExpiresAt().isAfter(Instant.now());
    }

    void markFamilyRevoked(String family) {
        connections.values().forEach(connection -> {
            Jwt jwt = connection.jwt;
            if (jwt != null && family.equals(jwt.getClaimAsString("sid"))) connection.revoked = true;
        });
    }

    void closeFamily(String family) {
        connections.forEach((id, connection) -> {
            Jwt jwt = connection.jwt;
            if (jwt != null && family.equals(jwt.getClaimAsString("sid"))) close(id, CloseStatus.POLICY_VIOLATION);
        });
    }

    @Scheduled(fixedDelay = 5000)
    void reap() {
        long now = System.nanoTime();
        Instant instant = Instant.now();
        var snapshot = Map.copyOf(connections);
        var families = snapshot.values().stream().map(connection -> connection.jwt)
                .filter(java.util.Objects::nonNull).map(this::family).collect(java.util.stream.Collectors.toUnmodifiableSet());
        var active = auth.activeFamilies(List.copyOf(families));
        for (var entry : snapshot.entrySet()) {
            Connection connection = entry.getValue();
            Jwt jwt = connection.jwt;
            // CONNECT may finish between the snapshot and the family lookup.
            boolean familyChecked = jwt != null && families.contains(family(jwt));
            if (now - connection.lastActivity.get() > inactivityNanos
                    || (familyChecked && (!jwt.getExpiresAt().isAfter(instant) || !active.contains(family(jwt))))) {
                close(entry.getKey(), CloseStatus.POLICY_VIOLATION);
            }
        }
    }

    private UUID family(Jwt jwt) { return UUID.fromString(jwt.getClaimAsString("sid")); }

    public Map<Long, State> states(long viewer, List<Long> users) {
        if (users.isEmpty()) return Map.of();
        var rows = jdbc.sql("""
                SELECT u.id, u.last_seen_at FROM users u WHERE u.id IN (:users) AND u.is_active
                AND NOT EXISTS (SELECT 1 FROM blocked_users b
                    WHERE (b.blocker_id = :viewer AND b.blocked_id = u.id)
                       OR (b.blocked_id = :viewer AND b.blocker_id = u.id))
                """).param("users", users).param("viewer", viewer)
                .query((rs, i) -> new ProfileState(rs.getLong(1), rs.getObject(2, OffsetDateTime.class))).list();
        Map<Long, State> result = new HashMap<>();
        for (ProfileState row : rows) {
            boolean active = online.containsKey(row.user());
            result.put(row.user(), new State(active, active ? null : row.seen()));
        }
        return result;
    }

    public int connections() { return connections.size(); }
    public int onlineUsers() { return online.size(); }

    private Object lock(long user) { return locks[Math.floorMod(Long.hashCode(user), locks.length)]; }

    private static final class Connection {
        final WebSocketSession session;
        final AtomicLong lastActivity;
        volatile Jwt jwt;
        volatile boolean revoked;

        Connection(WebSocketSession session, AtomicLong activity) {
            this.session = session;
            this.lastActivity = activity;
        }
    }

    private record ProfileState(long user, OffsetDateTime seen) {}
    public record State(boolean online, OffsetDateTime lastSeenAt) {}
    public record Transition(long userId, State state) {}
    public record Disconnected(long userId, String sessionId) {}
}
