package io.github.bagherialmas.webchat.auth;

import io.github.bagherialmas.webchat.common.ApiFailure;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

@Component
public final class SocketTickets {
    private static final Duration LIFETIME = Duration.ofSeconds(30);
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Ticket> tickets = new HashMap<>();

    synchronized String issue(Jwt owner) {
        purge();
        if (tickets.size() >= 5000) throw new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "SOCKET_TICKET_LIMIT");
        byte[] nonce = new byte[32];
        random.nextBytes(nonce);
        String value = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce);
        tickets.put(value, new Ticket(owner.getSubject(), owner.getClaimAsString("sid"), Instant.now().plus(LIFETIME)));
        return value;
    }

    public synchronized boolean consume(String value, Jwt owner) {
        if (value == null || value.length() != 43) return false;
        Ticket ticket = tickets.remove(value);
        return ticket != null && ticket.expiresAt().isAfter(Instant.now()) && ticket.userId().equals(owner.getSubject())
                && ticket.sessionId().equals(owner.getClaimAsString("sid"));
    }

    @Scheduled(fixedDelay = 30000)
    synchronized void purge() {
        Instant now = Instant.now();
        tickets.values().removeIf(ticket -> !ticket.expiresAt().isAfter(now));
    }

    private record Ticket(String userId, String sessionId, Instant expiresAt) {}
}
