package io.github.bagherialmas.webchat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.util.Objects;
import java.util.regex.Pattern;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"webchat.websocket.typing-timeout-seconds=1", "webchat.websocket.inactivity-seconds=8",
                "spring.servlet.multipart.max-file-size=128KB", "spring.servlet.multipart.max-request-size=160KB",
                "webchat.attachments.cleanup-interval-ms=500"})
@AutoConfigureMockMvc
@org.testcontainers.junit.jupiter.Testcontainers
class WebChatApplicationTests {

    @org.testcontainers.junit.jupiter.Container
    static final org.testcontainers.postgresql.PostgreSQLContainer POSTGRES =
            new org.testcontainers.postgresql.PostgreSQLContainer("postgres:18.4")
                    .withDatabaseName("webchat_test");

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path attachmentDirectory;

    @org.springframework.test.context.DynamicPropertySource
    static void database(org.springframework.test.context.DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("webchat.attachments.directory", () -> attachmentDirectory.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void publicPagesAreAccessibleAndProtectedPagesRequireAuthentication() throws Exception {
        mvc.perform(get("/login")).andExpect(status().isOk());
        mvc.perform(get("/register")).andExpect(status().isOk());
        mvc.perform(get("/home")).andExpect(redirectedUrl("/login"));
        mvc.perform(get("/private")).andExpect(redirectedUrl("/login"));
        mvc.perform(post("/register")).andExpect(status().isForbidden());

        Cookie invalidToken = new Cookie("webchat_token", "invalid");
        mvc.perform(get("/home").cookie(invalidToken))
                .andExpect(redirectedUrl("/login"))
                .andExpect(cookie().maxAge("webchat_token", 0));
        mvc.perform(get("/login").cookie(invalidToken)).andExpect(status().isOk());
    }

    @Test
    void userCanRegisterSignInViewHomeAndSignOut() throws Exception {
        MvcResult registerPage = mvc.perform(get("/register")).andReturn();
        mvc.perform(post("/register")
                        .cookie(csrfCookie(registerPage))
                        .param("_csrf", csrfValue(registerPage))
                        .param("name", "Mahdi <test>")
                        .param("username", "mahdi")
                        .param("email", "mahdi@example.com")
                        .param("password", "example-password"))
                .andExpect(redirectedUrl("/login?registered"));

        MvcResult loginPage = mvc.perform(get("/login")).andReturn();
        mvc.perform(post("/login")
                        .cookie(csrfCookie(loginPage))
                        .param("_csrf", csrfValue(loginPage))
                        .param("username", "mahdi@example.com")
                        .param("password", "wrong-password"))
                .andExpect(redirectedUrl("/login?error"));

        MvcResult login = mvc.perform(post("/login").secure(true)
                        .cookie(csrfCookie(loginPage))
                        .param("_csrf", csrfValue(loginPage))
                        .param("username", "MAHDI@example.com")
                        .param("password", "example-password"))
                .andExpect(redirectedUrl("/home"))
                .andExpect(cookie().httpOnly("webchat_token", true))
                .andExpect(cookie().secure("webchat_token", true))
                .andReturn();
        Cookie token = Objects.requireNonNull(login.getResponse().getCookie("webchat_token"));

        MvcResult home = mvc.perform(get("/home").cookie(token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Mahdi &lt;test&gt;")))
                .andReturn();

        mvc.perform(post("/logout").cookie(token, csrfCookie(home), Objects.requireNonNull(login.getResponse().getCookie("webchat_refresh")))
                        .param("_csrf", csrfValue(home)))
                .andExpect(redirectedUrl("/login?logout"))
                .andExpect(cookie().maxAge("webchat_token", 0));
        mvc.perform(get("/api/users/me").cookie(token)).andExpect(status().isUnauthorized());
    }

    @LocalServerPort
    int port;

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void refreshRotationRevokesReplayedFamily() throws Exception {
        JsonNode issued = registerAndLogin("refresh");
        String old = issued.path("refreshToken").asText();
        JsonNode rotated = response(mvc.perform(post("/api/auth/refresh").contentType("application/json")
                .content(json.writeValueAsString(Map.of("refreshToken", old))))
                .andExpect(status().isOk()).andReturn());
        mvc.perform(post("/api/auth/refresh").contentType("application/json")
                .content(json.writeValueAsString(Map.of("refreshToken", old))))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/users/me").header("Authorization", "Bearer " + rotated.path("accessToken").asText()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void privateChatPersistsOfflineMessagesAndSynchronizesReceipts() throws Exception {
        String alice = token("chat-alice");
        String bob = token("chat-bob");
        String outsider = token("chat-outsider");
        long aliceId = userId(alice);
        long bobId = userId(bob);
        long conversation = privateConversation(alice, bobId);
        assertThat(privateConversation(bob, aliceId)).isEqualTo(conversation);
        mvc.perform(get("/api/conversations/" + conversation + "/messages").header("Authorization", bearer(outsider)))
                .andExpect(status().isNotFound());

        long message;
        try (Stomp sender = new Stomp(alice)) {
            sender.subscribe("message-status");
            sender.subscribe("errors");
            String idempotency = UUID.randomUUID().toString();
            sender.send("send", Map.of("conversationId", conversation, "clientMessageId", idempotency,
                    "content", "offline message", "senderId", bobId));
            JsonNode sent = sender.await("message-status", "SENT").path("submission");
            message = sent.path("id").asLong();
            assertThat(sent.path("message").path("senderId").asLong()).isEqualTo(aliceId);
            assertThat(sent.path("sequenceNumber").asLong()).isEqualTo(1);
            sender.send("send", Map.of("conversationId", conversation, "clientMessageId", idempotency,
                    "content", "offline message"));
            assertThat(sender.await("message-status", "SENT").path("submission").path("id").asLong()).isEqualTo(message);
            sender.send("send", Map.of("conversationId", conversation, "clientMessageId", idempotency,
                    "content", "different content"));
            assertThat(sender.await("errors", "IDEMPOTENCY_CONFLICT").path("code").asText())
                    .isEqualTo("IDEMPOTENCY_CONFLICT");

            JsonNode history = response(mvc.perform(get("/api/conversations/" + conversation + "/messages")
                    .header("Authorization", bearer(bob))).andExpect(status().isOk()).andReturn());
            assertThat(history.size()).isEqualTo(1);
            assertThat(history.get(0).path("id").asLong()).isEqualTo(message);
            assertThat(history.get(0).path("readAt").isNull()).isTrue();
            assertThat(unread(bob)).isEqualTo(1);
            sender.send("delivered", Map.of("conversationId", conversation, "messageIds", List.of(message)));
            sender.await("errors", "RECEIPT_NOT_FOUND");

            try (Stomp receiver = new Stomp(bob)) {
                receiver.send("read", Map.of("conversationId", conversation, "messageIds", List.of(message)));
                sender.await("message-status", "RECEIPT");
                JsonNode read = message(alice, conversation, message);
                assertThat(read.path("readAt").asText()).isEqualTo(read.path("deliveredAt").asText());
                receiver.send("delivered", Map.of("conversationId", conversation, "messageIds", List.of(message)));
                assertThat(message(alice, conversation, message).path("readAt").asText())
                        .isEqualTo(read.path("readAt").asText());
                assertThat(unread(bob)).isZero();
                sender.send("edit", Map.of("conversationId", conversation, "messageId", message, "content", "edited text"));
                awaitContent(bob, conversation, message, "edited text");
                receiver.send("delete", Map.of("conversationId", conversation, "messageId", message, "mode", "DELETE_FOR_ME"));
                awaitHidden(bob, conversation, message);
                assertThat(message(alice, conversation, message).path("content").asText()).isEqualTo("edited text");
                sender.send("delete", Map.of("conversationId", conversation, "messageId", message, "mode", "DELETE_FOR_EVERYONE"));
                awaitContent(alice, conversation, message, null);
                mvc.perform(put("/api/blocks/" + aliceId).header("Authorization", bearer(bob)))
                        .andExpect(status().isNoContent());
                sender.send("send", Map.of("conversationId", conversation, "clientMessageId", UUID.randomUUID(),
                        "content", "blocked message"));
                sender.await("errors", "INTERACTION_BLOCKED");
            }
        }
        JsonNode sync = response(mvc.perform(get("/api/sync").param("after", "0").header("Authorization", bearer(alice)))
                .andExpect(status().isOk()).andReturn());
        assertThat(sync.path("nextRevision").asLong()).isEqualTo(sync.path("highWater").asLong());
        assertThat(sync.path("changes").size()).isGreaterThanOrEqualTo(5);
    }

    @Test
    void concurrentPrivateConversationCreationReturnsOneConversation() throws Exception {
        String alice = token("pair-alice");
        String bob = token("pair-bob");
        long a = userId(alice);
        long b = userId(bob);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> privateConversation(alice, b));
            var second = pool.submit(() -> privateConversation(bob, a));
            assertThat(first.get(8, TimeUnit.SECONDS)).isEqualTo(second.get(8, TimeUnit.SECONDS));
        }
    }

    @Test
    void stompRejectsInvalidCredentialsAndForeignSubscriptions() throws Exception {
        try (Stomp invalid = new Stomp()) {
            invalid.connect("invalid");
            assertThat(invalid.next()).startsWith("ERROR");
        }
        try (Stomp valid = new Stomp(token("socket-owner"))) {
            valid.frame("SUBSCRIBE", Map.of("id", "foreign", "destination", "/user/77/queue/messages"), "");
            assertThat(valid.next()).startsWith("ERROR");
        }
    }

    @Autowired
    org.springframework.jdbc.core.simple.JdbcClient jdbc;

    @Autowired
    org.springframework.security.oauth2.jwt.JwtEncoder encoder;

    @Autowired
    org.springframework.security.oauth2.jwt.JwtDecoder decoder;

    @Autowired
    org.springframework.transaction.support.TransactionTemplate transactions;

    @Autowired
    io.github.bagherialmas.webchat.sync.ChangeLog changeLog;

    @Test
    void rejectsExpiredTokensAndDisabledAccounts() throws Exception {
        String access = token("inactive");
        var current = decoder.decode(access);
        var now = java.time.Instant.now();
        var claims = org.springframework.security.oauth2.jwt.JwtClaimsSet.builder()
                .issuer("webchat").subject(current.getSubject()).issuedAt(now.minusSeconds(600))
                .expiresAt(now.minusSeconds(120)).claim("sid", current.getClaimAsString("sid")).build();
        var header = org.springframework.security.oauth2.jwt.JwsHeader
                .with(org.springframework.security.oauth2.jose.jws.MacAlgorithm.HS256).build();
        String expired = encoder.encode(org.springframework.security.oauth2.jwt.JwtEncoderParameters.from(header, claims))
                .getTokenValue();
        mvc.perform(get("/api/users/me").header("Authorization", bearer(expired))).andExpect(status().isUnauthorized());
        jdbc.sql("UPDATE users SET is_active = FALSE WHERE id = ?").param(userId(access)).update();
        mvc.perform(get("/api/users/me").header("Authorization", bearer(access))).andExpect(status().isUnauthorized());
    }

    @Test
    void committedStreamExcludesRolledBackChanges() throws Exception {
        String alice = token("rollback-alice");
        String bob = token("rollback-bob");
        long aliceId = userId(alice);
        long id = privateConversation(alice, userId(bob));
        long before = changeLog.highWater(aliceId);
        transactions.executeWithoutResult(status -> {
            changeLog.append(id, null, io.github.bagherialmas.webchat.sync.ChangeLog.Kind.CONVERSATION, aliceId);
            status.setRollbackOnly();
        });
        assertThat(changeLog.highWater(aliceId)).isEqualTo(before);
        assertThat(changeLog.since(aliceId, before, null, 50).changes()).isEmpty();
    }

    @Test
    void concurrentMessagesPreserveOrderingAndReplyVisibility() throws Exception {
        String alice = token("ordered-alice");
        String bob = token("ordered-bob");
        long aliceId = userId(alice);
        long bobId = userId(bob);
        mvc.perform(post("/api/conversations").header("Authorization", bearer(alice)).contentType("application/json")
                .content(json.writeValueAsString(Map.of("userId", aliceId)))).andExpect(status().isBadRequest());
        long conversation = privateConversation(alice, bobId);
        try (Stomp first = new Stomp(alice); Stomp second = new Stomp(bob)) {
            first.subscribe("message-status");
            first.subscribe("errors");
            second.subscribe("message-status");
            first.send("send", Map.of("conversationId", conversation, "clientMessageId", UUID.randomUUID(), "content", "first"));
            second.send("send", Map.of("conversationId", conversation, "clientMessageId", UUID.randomUUID(), "content", "second"));
            var one = first.await("message-status", "SENT").path("submission");
            var two = second.await("message-status", "SENT").path("submission");
            assertThat(List.of(one.path("sequenceNumber").asLong(), two.path("sequenceNumber").asLong()))
                    .containsExactlyInAnyOrder(1L, 2L);
            long original = one.path("id").asLong();
            first.send("send", Map.of("conversationId", conversation, "clientMessageId", UUID.randomUUID(),
                    "content", "reply", "replyToMessageId", original));
            var reply = first.await("message-status", "SENT").path("submission");
            long replyId = reply.path("id").asLong();
            assertThat(message(bob, conversation, replyId).path("replyPreview").asText()).isEqualTo("first");
            first.send("delete", Map.of("conversationId", conversation, "messageId", original, "mode", "DELETE_FOR_EVERYONE"));
            awaitContent(bob, conversation, original, null);
            assertThat(message(bob, conversation, replyId).path("replyPreview").isNull()).isTrue();
            first.send("send", Map.of("conversationId", conversation, "clientMessageId", UUID.randomUUID(),
                    "content", "unavailable parent", "replyToMessageId", original));
            first.await("errors", "INVALID_REPLY");
            JsonNode history = response(mvc.perform(get("/api/conversations/" + conversation + "/messages")
                    .param("beforeSequence", "3").param("limit", "1").header("Authorization", bearer(bob)))
                    .andExpect(status().isOk()).andReturn());
            assertThat(history.get(0).path("sequenceNumber").asLong()).isEqualTo(2);
            JsonNode search = response(mvc.perform(get("/api/conversations/" + conversation + "/messages/search")
                    .param("q", "first").header("Authorization", bearer(bob))).andExpect(status().isOk()).andReturn());
            assertThat(search.isEmpty()).isTrue();
        }
    }

    @Test
    void multipleConnectionsKeepPresenceOnlineUntilFinalDisconnect() throws Exception {
        String alice = token("presence-alice");
        String bob = token("presence-bob");
        long conversation = privateConversation(alice, userId(bob));
        try (Stomp sender = new Stomp(alice)) {
            sender.subscribe("presence");
            sender.subscribe("typing");
            try (Stomp first = new Stomp(bob)) {
                assertThat(sender.await("presence", "online" + (char) 34 + ":true").path("state").path("online").asBoolean()).isTrue();
                try (Stomp second = new Stomp(bob)) {
                    first.send("typing", Map.of("conversationId", conversation, "typing", true));
                    sender.await("typing", "TYPING_STARTED");
                    sender.await("typing", "TYPING_STOPPED");
                }
                JsonNode view = response(mvc.perform(get("/api/conversations/" + conversation)
                        .header("Authorization", bearer(alice))).andExpect(status().isOk()).andReturn());
                assertThat(view.path("presence").path("online").asBoolean()).isTrue();
            }
            JsonNode offline = sender.await("presence", "online" + (char) 34 + ":false");
            assertThat(offline.path("state").path("lastSeenAt").isString()).isTrue();
        }
    }

    @Test
    void flywayUpgradesExistingAccountWithoutLosingPasswordHash() throws Exception {
        var config = org.flywaydb.core.Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("upgrade_test").defaultSchema("upgrade_test");
        config.target("1").load().migrate();
        jdbc.sql("""
                INSERT INTO upgrade_test.accounts(email, display_name, password_hash) VALUES (?, ?, ?)
                """).params("legacy@example.com", "Legacy", "previous-hash").update();
        config.target("6").load().migrate();
        String account = jdbc.sql("""
                SELECT username || ':' || password_hash FROM upgrade_test.users WHERE email = ?
                """).param("legacy@example.com").query(String.class).single();
        assertThat(account).isEqualTo("user-1:previous-hash");
    }

    @Test
    void registrationIsRateLimitedByIp() throws Exception {
        String body = json.writeValueAsString(Map.of("username", "rate-user", "email", "rate@example.com",
                "displayName", "Rate", "password", "example-password"));
        for (int attempt = 0; attempt < 13; attempt++) {
            var result = mvc.perform(post("/api/auth/register").with(request -> {
                request.setRemoteAddr("198.51.100.35");
                return request;
            }).contentType("application/json").content(body));
            if (attempt == 0) result.andExpect(status().isCreated());
            else if (attempt == 12) result.andExpect(status().isTooManyRequests());
            else result.andExpect(status().isConflict());
        }
    }

    @Test
    void browserSocketTicketsAreBoundAndSingleUse() throws Exception {
        JsonNode issued = registerAndLogin("browser-ticket");
        String access = issued.path("accessToken").asText();
        String ticket = response(mvc.perform(get("/api/socket-csrf")
                .cookie(new Cookie("webchat_token", access))).andExpect(status().isOk()).andReturn())
                .path("token").asText();
        try (Stomp browser = new Stomp(access, "http://localhost:8080")) {
            browser.browserConnect(ticket);
            assertThat(browser.next()).startsWith("CONNECTED");
        }
        try (Stomp replay = new Stomp(access, "http://localhost:8080")) {
            replay.browserConnect(ticket);
            assertThat(replay.next()).startsWith("ERROR");
        }
    }

    @Test
    void deliveryThenReadThroughPreservesDeliveryTimestamp() throws Exception {
        String alice = token("delivery-alice");
        String bob = token("delivery-bob");
        long id = privateConversation(alice, userId(bob));
        try (Stomp sender = new Stomp(alice); Stomp receiver = new Stomp(bob)) {
            sender.subscribe("message-status");
            sender.send("send", Map.of("conversationId", id, "clientMessageId", UUID.randomUUID(), "content", "a message"));
            var sent = sender.await("message-status", "SENT").path("submission");
            long messageId = sent.path("id").asLong();
            receiver.send("delivered", Map.of("conversationId", id, "messageIds", List.of(messageId)));
            sender.await("message-status", "RECEIPT");
            JsonNode delivered = message(alice, id, messageId);
            assertThat(delivered.path("deliveredAt").isString()).isTrue();
            assertThat(delivered.path("readAt").isNull()).isTrue();
            assertThat(unread(bob)).isEqualTo(1);
            receiver.send("read", Map.of("conversationId", id, "throughSequence", sent.path("sequenceNumber").asLong()));
            sender.await("message-status", "READ_THROUGH");
            JsonNode read = message(alice, id, messageId);
            assertThat(read.path("deliveredAt").asText()).isEqualTo(delivered.path("deliveredAt").asText());
            assertThat(read.path("readAt").isString()).isTrue();
            assertThat(unread(bob)).isZero();
        }
    }

    @Test
    void inactivityClosesSocketAndAllowsReconnection() throws Exception {
        String token = token("inactive-socket");
        try (Stomp connection = new Stomp(token)) {
            assertThat(connection.closed.get(16, TimeUnit.SECONDS)).isEqualTo(1008);
        }
        try (Stomp reconnected = new Stomp(token)) {
            assertThat(reconnected.socket.isInputClosed()).isFalse();
        }
    }

    @Test
    void logoutClosesSocketAndRevokesRefresh() throws Exception {
        JsonNode issued = registerAndLogin("revoked-socket");
        try (Stomp connection = new Stomp(issued.path("accessToken").asText())) {
            String body = json.writeValueAsString(Map.of("refreshToken", issued.path("refreshToken").asText()));
            mvc.perform(post("/api/auth/logout").contentType("application/json").content(body))
                    .andExpect(status().isNoContent());
            assertThat(connection.closed.get(8, TimeUnit.SECONDS)).isEqualTo(1008);
            mvc.perform(post("/api/auth/refresh").contentType("application/json").content(body))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void concurrentReceiptBatchesRemainMonotonicAndRecoverable() throws Exception {
        String alice = token("ack-alice");
        String bob = token("ack-bob");
        long id = privateConversation(alice, userId(bob));
        try (Stomp sender = new Stomp(alice); Stomp first = new Stomp(bob); Stomp second = new Stomp(bob)) {
            sender.subscribe("message-status");
            sender.send("send", Map.of("conversationId", id, "clientMessageId", UUID.randomUUID(), "content", "one"));
            long one = sender.await("message-status", "SENT").path("submission").path("id").asLong();
            sender.send("send", Map.of("conversationId", id, "clientMessageId", UUID.randomUUID(), "content", "two"));
            long two = sender.await("message-status", "SENT").path("submission").path("id").asLong();
            var payload = Map.of("conversationId", id, "messageIds", List.of(one, two));
            first.send("delivered", payload);
            second.send("read", payload);
            for (int attempt = 0; attempt < 30 && unread(bob) > 0; attempt++) Thread.sleep(100);
            assertThat(unread(bob)).isZero();
            JsonNode batch = response(mvc.perform(get("/api/conversations/" + id + "/messages/lookup")
                            .param("ids", one + "," + two).header("Authorization", bearer(alice)))
                    .andExpect(status().isOk()).andReturn());
            assertThat(batch.size()).isEqualTo(2);
            for (JsonNode row : batch) {
                var delivered = java.time.OffsetDateTime.parse(row.path("deliveredAt").asText());
                var read = java.time.OffsetDateTime.parse(row.path("readAt").asText());
                assertThat(read).isAfterOrEqualTo(delivered);
            }
        }
    }

    @Test
    void syncKeepsCapturedWatermarkWhileNewChangesCommit() throws Exception {
        String alice = token("sync-alice");
        String bob = token("sync-bob");
        long user = userId(alice);
        long id = privateConversation(alice, userId(bob));
        for (int i = 0; i < 3; i++) transactions.executeWithoutResult(status ->
                changeLog.append(id, null, io.github.bagherialmas.webchat.sync.ChangeLog.Kind.CONVERSATION, user));
        var first = changeLog.since(user, 0, null, 2);
        transactions.executeWithoutResult(status ->
                changeLog.append(id, null, io.github.bagherialmas.webchat.sync.ChangeLog.Kind.CONVERSATION, user));
        var second = changeLog.since(user, first.nextRevision(), first.highWater(), 2);
        assertThat(second.nextRevision()).isEqualTo(first.highWater());
        assertThat(second.changes()).extracting(io.github.bagherialmas.webchat.sync.ChangeLog.Change::revision)
                .containsExactly(3L, 4L);
        assertThat(changeLog.since(user, second.nextRevision(), null, 2).changes())
                .extracting(io.github.bagherialmas.webchat.sync.ChangeLog.Change::revision).containsExactly(5L);
    }

    @Test
    void receiptInsertFailureRollsBackMessageAndSuppressesSent() throws Exception {
        String alice = token("sent-rollback-alice");
        String bob = token("sent-rollback-bob");
        long user = userId(alice);
        long id = privateConversation(alice, userId(bob));
        long before = changeLog.highWater(user);
        jdbc.sql("""
                CREATE FUNCTION reject_test_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF EXISTS (SELECT 1 FROM messages WHERE id = NEW.message_id AND content = 'forced rollback') THEN
                    RAISE EXCEPTION 'test receipt constraint' USING ERRCODE = '23514';
                  END IF;
                  RETURN NEW;
                END;
                $$
                """).update();
        jdbc.sql("CREATE TRIGGER reject_test_receipt BEFORE INSERT ON message_receipts FOR EACH ROW EXECUTE FUNCTION reject_test_receipt()")
                .update();
        try (Stomp sender = new Stomp(alice)) {
            sender.subscribe("message-status");
            sender.subscribe("errors");
            sender.send("send", Map.of("conversationId", id, "clientMessageId", UUID.randomUUID(), "content", "forced rollback"));
            assertThat(sender.next()).contains("subscription:errors", "TRANSACTION_CONFLICT").doesNotContain("SENT");
            assertThat(changeLog.highWater(user)).isEqualTo(before);
            assertThat(jdbc.sql("SELECT last_sequence FROM conversations WHERE id = ?").param(id).query(Long.class).single())
                    .isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM messages WHERE conversation_id = ?").param(id).query(Long.class).single())
                    .isZero();
        } finally {
            jdbc.sql("DROP TRIGGER reject_test_receipt ON message_receipts").update();
            jdbc.sql("DROP FUNCTION reject_test_receipt()").update();
        }
    }

    @Test
    void sendWaitsForConcurrentBlockAndUsesTheCommittedPolicy() throws Exception {
        String alice = token("block-race-alice");
        String bob = token("block-race-bob");
        long a = userId(alice);
        long b = userId(bob);
        long conversation = privateConversation(alice, b);
        try (Stomp sender = new Stomp(alice)) {
            sender.subscribe("errors");
            transactions.executeWithoutResult(status -> {
                jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                        .param(Math.min(a, b) + ":" + Math.max(a, b)).query((rs, row) -> true).single();
                jdbc.sql("INSERT INTO blocked_users(blocker_id, blocked_id) VALUES (?, ?)").params(b, a).update();
                sender.send("send", Map.of("conversationId", conversation, "clientMessageId", UUID.randomUUID(),
                        "content", "must be blocked"));
            });
            sender.await("errors", "INTERACTION_BLOCKED");
            assertThat(jdbc.sql("SELECT count(*) FROM messages WHERE conversation_id = ?")
                    .param(conversation).query(Long.class).single()).isZero();
        }
    }

    @Test
    void privateAttachmentCanBeRetriedStreamedAndDeleted() throws Exception {
        String alice = token("image-alice");
        String bob = token("image-bob");
        String outsider = token("image-outsider");
        long id = privateConversation(alice, userId(bob));
        byte[] image = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jR1sAAAAASUVORK5CYII=");
        var picture = uploadFile(alice, id, "../pixel.png", "text/html", image);
        assertThat(picture.path("kind").asText()).isEqualTo("IMAGE");
        assertThat(picture.path("filename").asText()).isEqualTo("pixel.png");
        String attachmentId = picture.path("id").asText();
        String url = "/api/conversations/" + id + "/attachments/" + attachmentId;
        mvc.perform(get(url).header("Authorization", bearer(bob))).andExpect(status().isNotFound());
        try (Stomp sender = new Stomp(alice); Stomp receiver = new Stomp(bob)) {
            sender.subscribe("errors");
            sender.subscribe("message-status");
            sender.subscribe("message-events");
            receiver.subscribe("message-events");
            var payload = Map.of("conversationId", id, "clientMessageId", UUID.randomUUID(),
                    "attachmentId", attachmentId, "content", "image caption");
            sender.send("send", payload);
            var original = sender.await("message-status", "SENT").path("submission");
            long message = original.path("id").asLong();
            assertThat(original.path("message").path("attachment").path("id").asText()).isEqualTo(attachmentId);
            sender.send("send", payload);
            assertThat(sender.await("message-status", "SENT").path("submission").path("id").asLong()).isEqualTo(message);
            sender.send("send", Map.of("conversationId", id, "clientMessageId", UUID.randomUUID(), "attachmentId", attachmentId));
            sender.await("errors", "ATTACHMENT_NOT_AVAILABLE");
            mvc.perform(get(url).header("Authorization", bearer(outsider))).andExpect(status().isNotFound());
            mvc.perform(get(url).header("Authorization", bearer(bob)).header("Range", "bytes=0-7"))
                    .andExpect(status().isPartialContent()).andExpect(content().contentType("image/png"))
                    .andExpect(content().bytes(java.util.Arrays.copyOf(image, 8)));
            receiver.send("delete", Map.of("conversationId", id, "messageId", message, "mode", "DELETE_FOR_ME"));
            receiver.await("message-events", "HIDE");
            mvc.perform(get(url).header("Authorization", bearer(bob))).andExpect(status().isNotFound());
            mvc.perform(get(url).header("Authorization", bearer(alice))).andExpect(status().isOk());
            sender.send("delete", Map.of("conversationId", id, "messageId", message, "mode", "DELETE_FOR_EVERYONE"));
            sender.await("message-events", "DELETE");
            mvc.perform(get(url).header("Authorization", bearer(alice))).andExpect(status().isNotFound());
            assertThat(message(alice, id, message).path("attachment").isNull()).isTrue();
            awaitAttachmentRemoval(attachmentId);
        }
    }

    @Test
    void validatesFileSizeAndOwnershipAndRechecksBlocksWhenSending() throws Exception {
        String alice = token("file-alice");
        String bob = token("file-bob");
        long aliceId = userId(alice);
        long id = privateConversation(alice, userId(bob));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart(
                        "/api/conversations/" + id + "/attachments")
                .file(new org.springframework.mock.web.MockMultipartFile("file", "too-big.bin",
                        "application/octet-stream", new byte[128 * 1024 + 1]))
                .header("Authorization", bearer(alice))).andExpect(status().isPayloadTooLarge());
        var document = uploadFile(alice, id, "active.svg", "image/svg+xml",
                "<svg xmlns='http://www.w3.org/2000/svg'/>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(document.path("kind").asText()).isEqualTo("FILE");
        assertThat(document.path("mediaType").asText()).isEqualTo("application/octet-stream");
        String attachment = document.path("id").asText();
        var payload = Map.of("conversationId", id, "clientMessageId", UUID.randomUUID(), "attachmentId", attachment);
        try (Stomp receiver = new Stomp(bob); Stomp sender = new Stomp(alice)) {
            receiver.subscribe("errors");
            sender.subscribe("errors");
            receiver.send("send", payload);
            receiver.await("errors", "ATTACHMENT_NOT_AVAILABLE");
            mvc.perform(put("/api/blocks/" + aliceId).header("Authorization", bearer(bob)))
                    .andExpect(status().isNoContent());
            sender.send("send", payload);
            sender.await("errors", "INTERACTION_BLOCKED");
        }
        jdbc.sql("UPDATE message_attachments SET purge_at = statement_timestamp() WHERE id = ?")
                .param(UUID.fromString(attachment)).update();
        awaitAttachmentRemoval(attachment);
    }

    private JsonNode uploadFile(String token, long conversation, String name, String contentType, byte[] bytes)
            throws Exception {
        return response(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart(
                        "/api/conversations/" + conversation + "/attachments")
                .file(new org.springframework.mock.web.MockMultipartFile("file", name, contentType, bytes))
                .header("Authorization", bearer(token))).andExpect(status().isCreated()).andReturn());
    }

    private void awaitAttachmentRemoval(String id) throws Exception {
        var path = attachmentDirectory.resolve(id);
        for (int attempt = 0; attempt < 30 && java.nio.file.Files.exists(path); attempt++) Thread.sleep(100);
        assertThat(path).doesNotExist();
    }

    private JsonNode registerAndLogin(String username) throws Exception {
        mvc.perform(post("/api/auth/register").with(request -> {
                    request.setRemoteAddr("192.0.2." + Math.floorMod(username.hashCode(), 255));
                    return request;
                }).contentType("application/json").content(json.writeValueAsString(Map.of(
                "username", username, "email", username + "@example.com", "displayName", username, "password", "example-password"))))
                .andExpect(status().isCreated());
        return response(mvc.perform(post("/api/auth/login").contentType("application/json").content(json.writeValueAsString(Map.of(
                "identifier", username, "password", "example-password")))).andExpect(status().isOk()).andReturn());
    }

    private String token(String username) throws Exception { return registerAndLogin(username).path("accessToken").asText(); }
    private String bearer(String token) { return "Bearer " + token; }

    private long userId(String token) throws Exception {
        return response(mvc.perform(get("/api/users/me").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andReturn()).path("id").asLong();
    }

    private long privateConversation(String token, long peer) throws Exception {
        return response(mvc.perform(post("/api/conversations").header("Authorization", bearer(token))
                .contentType("application/json").content(json.writeValueAsString(Map.of("userId", peer))))
                .andExpect(status().isOk()).andReturn()).path("conversation").path("id").asLong();
    }

    private JsonNode message(String token, long conversation, long message) throws Exception {
        return response(mvc.perform(get("/api/conversations/" + conversation + "/messages/" + message)
                .header("Authorization", bearer(token))).andExpect(status().isOk()).andReturn());
    }

    private long unread(String token) throws Exception {
        return response(mvc.perform(get("/api/unread-count").header("Authorization", bearer(token)))
                .andExpect(status().isOk()).andReturn()).path("count").asLong();
    }

    private void awaitContent(String token, long conversation, long message, String expected) throws Exception {
        for (int attempt = 0; attempt < 30; attempt++) {
            if (Objects.equals(message(token, conversation, message).path("content").asString(null), expected)) return;
            Thread.sleep(100);
        }
        assertThat(message(token, conversation, message).path("content").asString(null)).isEqualTo(expected);
    }

    private void awaitHidden(String token, long conversation, long message) throws Exception {
        for (int attempt = 0; attempt < 30; attempt++) {
            int status = mvc.perform(get("/api/conversations/" + conversation + "/messages/" + message)
                    .header("Authorization", bearer(token))).andReturn().getResponse().getStatus();
            if (status == 404) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Message remains visible to recipient");
    }

    private JsonNode response(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsByteArray());
    }

    private final class Stomp implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<String> incoming = new LinkedBlockingQueue<>();
        private final StringBuilder buffer = new StringBuilder();
        private final java.util.concurrent.CompletableFuture<Integer> closed = new java.util.concurrent.CompletableFuture<>();
        private final HttpClient client = HttpClient.newHttpClient();
        private final WebSocket socket;

        Stomp() { this(null, null); }

        Stomp(String access, String origin) {
            var builder = client.newWebSocketBuilder().subprotocols("v12.stomp")
                    .connectTimeout(java.time.Duration.ofSeconds(5));
            if (origin != null) builder.header("Origin", origin);
            if (access != null) builder.header("Cookie", "webchat_token=" + access);
            socket = builder.buildAsync(URI.create("ws://localhost:" + port + "/ws"), this).join();
        }

        void browserConnect(String ticket) {
            frame("CONNECT", Map.of("accept-version", "1.2", "host", "localhost", "X-XSRF-TOKEN", ticket), "");
        }

        Stomp(String token) throws Exception {
            this();
            connect(token);
            assertThat(next()).startsWith("CONNECTED");
        }

        void connect(String token) {
            frame("CONNECT", Map.of("accept-version", "1.2", "host", "localhost", "Authorization", bearer(token)), "");
        }

        void subscribe(String queue) {
            frame("SUBSCRIBE", Map.of("id", queue, "destination", "/user/queue/" + queue), "");
        }

        void send(String destination, Map<String, ?> fields) {
            var payload = new java.util.HashMap<String, Object>(fields);
            payload.put("correlationId", UUID.randomUUID());
            frame("SEND", Map.of("destination", "/app/chat." + destination, "content-type", "application/json"),
                    json.writeValueAsString(payload));
        }

        void frame(String type, Map<String, String> headers, String body) {
            var frame = new StringBuilder(type).append('\n');
            headers.forEach((name, value) -> frame.append(name).append(':').append(value).append('\n'));
            socket.sendText(frame.append('\n').append(body).append('\0').toString(), true).join();
        }

        String next() throws Exception {
            String frame = incoming.poll(5, TimeUnit.SECONDS);
            assertThat(frame).as("incoming STOMP frame").isNotNull();
            return frame;
        }

        JsonNode await(String queue, String marker) throws Exception {
            for (int attempt = 0; attempt < 12; attempt++) {
                String frame = next();
                if (frame.contains("subscription:" + queue + "\n") && frame.contains(marker)) {
                    return json.readTree(frame.substring(frame.indexOf("\n\n") + 2));
                }
            }
            throw new AssertionError("Expected event " + marker);
        }

        @Override public java.util.concurrent.CompletionStage<?> onText(WebSocket ws, CharSequence text, boolean last) {
            buffer.append(text);
            int separator;
            while ((separator = buffer.indexOf("\0")) >= 0) {
                incoming.add(buffer.substring(0, separator).stripLeading());
                buffer.delete(0, separator + 1);
            }
            ws.request(1);
            return null;
        }

        @Override public java.util.concurrent.CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            closed.complete(status);
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }

        @Override public void close() {
            socket.abort();
            client.shutdownNow();
        }
    }

    private Cookie csrfCookie(MvcResult page) {
        return Objects.requireNonNull(page.getResponse().getCookie("XSRF-TOKEN"));
    }

    private String csrfValue(MvcResult page) throws Exception {
        var matcher = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"")
                .matcher(page.getResponse().getContentAsString());
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }
}
