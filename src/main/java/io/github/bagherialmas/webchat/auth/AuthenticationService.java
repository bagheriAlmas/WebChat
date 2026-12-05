package io.github.bagherialmas.webchat.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.user.Account;
import io.github.bagherialmas.webchat.user.AccountRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AuthenticationService {
    public static final Duration ACCESS_LIFETIME = Duration.ofMinutes(15);
    public static final Duration SESSION_LIFETIME = Duration.ofDays(30);
    public static final String ISSUER = "webchat";

    private final AccountRepository accounts;
    private final PasswordEncoder passwords;
    private final JwtEncoder encoder;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ApplicationEventPublisher events;
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash;

    public AuthenticationService(AccountRepository accounts, PasswordEncoder passwords, JwtEncoder encoder,
                                 JdbcClient jdbc, TransactionTemplate transactions, ApplicationEventPublisher events) {
        this.accounts = accounts;
        this.passwords = passwords;
        this.encoder = encoder;
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.events = events;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    public void register(String username, String email, String name, String password) {
        String handle = normalize(username);
        String address = normalize(email);
        String display = name.strip();
        if (!handle.matches("[a-z0-9][a-z0-9_.-]{2,39}") || !address.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")
                || address.length() > 254 || display.isBlank() || display.length() > 100
                || password.length() < 8 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw ApiFailure.invalid("INVALID_REGISTRATION");
        }
        try {
            accounts.saveAndFlush(new Account(handle, address, display, passwords.encode(password)));
        } catch (DataIntegrityViolationException failure) {
            if (accounts.findByEmail(address).isEmpty() && accounts.findByUsername(handle).isEmpty()) {
                throw failure;
            }
            throw ApiFailure.conflict("ACCOUNT_ALREADY_EXISTS");
        }
    }

    public Tokens login(String identifier, String password) {
        String key = normalize(identifier);
        Account account = (key.contains("@") ? accounts.findByEmail(key) : accounts.findByUsername(key)).orElse(null);
        String hash = account == null ? dummyHash : account.passwordHash();
        if (password.getBytes(StandardCharsets.UTF_8).length > 72 || !passwords.matches(password, hash)
                || account == null || !account.active()) {
            throw ApiFailure.unauthorized();
        }
        return transactions.execute(status -> {
            UUID session = UUID.randomUUID();
            OffsetDateTime expires = OffsetDateTime.now(ZoneOffset.UTC).plus(SESSION_LIFETIME);
            jdbc.sql("INSERT INTO auth_sessions(id, user_id, expires_at) VALUES (?, ?, ?)")
                    .params(session, account.id(), expires).update();
            return issue(account, session, expires);
        });
    }

    public Tokens refresh(String token) {
        if (token == null || token.length() != 43) throw ApiFailure.unauthorized();
        Tokens tokens = transactions.execute(status -> {
            String hash = digest(token);
            UUID session = jdbc.sql("SELECT session_id FROM refresh_tokens WHERE token_hash = ?")
                    .param(hash).query(UUID.class).optional().orElse(null);
            if (session == null) return null;
            Session row = jdbc.sql("""
                    SELECT user_id, expires_at FROM auth_sessions
                    WHERE id = ? AND revoked_at IS NULL AND expires_at > CURRENT_TIMESTAMP FOR UPDATE
                    """).param(session).query((rs, i) -> new Session(rs.getLong(1),
                    rs.getObject(2, OffsetDateTime.class))).optional().orElse(null);
            if (row == null) return null;
            int touched = jdbc.sql("""
                    UPDATE refresh_tokens SET used_at = CURRENT_TIMESTAMP
                    WHERE token_hash = ? AND used_at IS NULL
                    """).param(hash).update();
            if (touched == 0) {
                revoke(session);
                return null;
            }
            return accounts.findById(row.userId()).filter(Account::active)
                    .map(account -> issue(account, session, row.expiresAt())).orElse(null);
        });
        if (tokens == null) throw ApiFailure.unauthorized();
        return tokens;
    }

    public void logout(String refreshToken, Jwt jwt) {
        if (jwt != null) {
            revoke(UUID.fromString(jwt.getClaimAsString("sid")));
        } else if (refreshToken != null && refreshToken.length() == 43) {
            jdbc.sql("SELECT session_id FROM refresh_tokens WHERE token_hash = ?")
                    .param(digest(refreshToken)).query(UUID.class).optional().ifPresent(this::revoke);
        }
    }

    private void revoke(UUID session) {
        int revoked = jdbc.sql("UPDATE auth_sessions SET revoked_at = CURRENT_TIMESTAMP WHERE id = ? AND revoked_at IS NULL")
                .param(session).update();
        if (revoked > 0) events.publishEvent(new SessionRevoked(session));
    }

    @Scheduled(fixedDelay = 3600000)
    void purgeExpiredSessions() {
        jdbc.sql("""
                DELETE FROM auth_sessions WHERE id IN (SELECT id FROM auth_sessions
                    WHERE expires_at < CURRENT_TIMESTAMP ORDER BY expires_at LIMIT 10000)
                """).update();
    }

    public boolean active(Jwt jwt) {
        long userId;
        UUID session;
        try {
            userId = userId(jwt);
            session = UUID.fromString(jwt.getClaimAsString("sid"));
        } catch (IllegalArgumentException | NullPointerException failure) {
            return false;
        }
        return jwt.getExpiresAt() != null && jwt.getExpiresAt().isAfter(Instant.now()) && jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM auth_sessions s JOIN users u ON u.id = s.user_id
                    WHERE s.id = ? AND s.user_id = ? AND s.revoked_at IS NULL
                      AND s.expires_at > CURRENT_TIMESTAMP AND u.is_active)
                """).params(session, userId).query(Boolean.class).single();
    }

    public java.util.Set<UUID> activeFamilies(List<UUID> families) {
        if (families.isEmpty()) return java.util.Set.of();
        return java.util.Set.copyOf(jdbc.sql("""
                SELECT s.id FROM auth_sessions s JOIN users u ON u.id = s.user_id
                WHERE s.id IN (:families) AND s.revoked_at IS NULL
                    AND s.expires_at > CURRENT_TIMESTAMP AND u.is_active
                """).param("families", families).query(UUID.class).list());
    }

    private Tokens issue(Account account, UUID session, OffsetDateTime sessionExpires) {
        byte[] entropy = new byte[32];
        random.nextBytes(entropy);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        jdbc.sql("INSERT INTO refresh_tokens(token_hash, session_id) VALUES (?, ?)")
                .params(digest(refresh), session).update();
        Instant now = Instant.now();
        Instant expires = now.plus(ACCESS_LIFETIME);
        if (sessionExpires.toInstant().isBefore(expires)) expires = sessionExpires.toInstant();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer(ISSUER).subject(account.id().toString())
                .issuedAt(now).expiresAt(expires).claim("sid", session.toString())
                .claim("name", account.displayName()).claim("roles", List.of("USER")).build();
        String access = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
        return new Tokens(access, refresh, expires, sessionExpires.toInstant());
    }

    public static long userId(Jwt jwt) { return Long.parseLong(jwt.getSubject()); }

    public static String normalize(String value) { return value.strip().toLowerCase(Locale.ROOT); }

    public static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    public record Tokens(String accessToken, String refreshToken, Instant expiresAt, Instant refreshExpiresAt) {
        @Override public String toString() { return "Tokens[redacted]"; }
    }
    public record SessionRevoked(UUID sessionId) {}
    private record Session(long userId, OffsetDateTime expiresAt) {}
}
