package io.github.bagherialmas.webchat.sync;

import java.util.List;

import io.github.bagherialmas.webchat.common.ApiFailure;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ChangeLog {
    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;

    ChangeLog(JdbcClient jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(long conversation, Long message, Kind kind, long... users) {
        for (long user : java.util.Arrays.stream(users).distinct().sorted().toArray()) {
            long revision = jdbc.sql("UPDATE users SET sync_revision = sync_revision + 1 WHERE id = ? RETURNING sync_revision")
                    .param(user).query(Long.class).single();
            jdbc.sql("INSERT INTO chat_changes(user_id, revision, kind, conversation_id, message_id, created_at) VALUES (?, ?, ?, ?, ?, statement_timestamp())")
                    .params(java.util.Arrays.asList(user, revision, kind.name(), conversation, message)).update();
            events.publishEvent(new Change(user, revision, kind, conversation, message));
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void appendMessages(long conversation, List<Long> messages, Kind kind, long... users) {
        if (messages.isEmpty()) return;
        for (long user : java.util.Arrays.stream(users).distinct().sorted().toArray()) {
            long high = jdbc.sql("""
                    UPDATE users SET sync_revision = sync_revision + ? WHERE id = ? RETURNING sync_revision
                    """).params(messages.size(), user).query(Long.class).single();
            long previous = high - messages.size();
            jdbc.sql("""
                    INSERT INTO chat_changes(user_id, revision, kind, conversation_id, message_id, created_at)
                    SELECT :user, :previous + i, :kind, :conversation, message, statement_timestamp()
                    FROM unnest(ARRAY[:messages]::bigint[]) WITH ORDINALITY AS batch(message, i)
                    """).param("user", user).param("previous", previous).param("kind", kind.name())
                    .param("conversation", conversation).param("messages", messages).update();
            for (int i = 0; i < messages.size(); i++) {
                events.publishEvent(new Change(user, previous + i + 1, kind, conversation, messages.get(i)));
            }
        }
    }

    public long highWater(long user) {
        return jdbc.sql("SELECT sync_revision FROM users WHERE id = ?").param(user).query(Long.class).single();
    }

    public Page since(long user, long after, Long through, int size) {
        long current = highWater(user);
        long high = through == null ? current : through;
        if (after < 0 || high < after || high > current || size < 1 || size > 100) {
            throw ApiFailure.invalid("INVALID_CURSOR");
        }
        List<Change> rows = jdbc.sql("""
                SELECT user_id, revision, kind, conversation_id, message_id FROM chat_changes
                WHERE user_id = ? AND revision > ? AND revision <= ? ORDER BY revision LIMIT ?
                """).params(user, after, high, size)
                .query((rs, i) -> new Change(rs.getLong(1), rs.getLong(2), Kind.valueOf(rs.getString(3)),
                        rs.getLong(4), rs.getObject(5, Long.class))).list();
        long expected = after;
        for (Change change : rows) {
            if (change.revision() != ++expected) throw ApiFailure.conflict("SYNC_RESET_REQUIRED");
        }
        if (rows.size() < size && expected < high) throw ApiFailure.conflict("SYNC_RESET_REQUIRED");
        return new Page(high, rows.isEmpty() ? after : rows.getLast().revision(), rows);
    }

    @Scheduled(fixedDelay = 3600000)
    void prune() {
        jdbc.sql("""
                DELETE FROM chat_changes WHERE (user_id, revision) IN (
                    SELECT user_id, revision FROM chat_changes
                    WHERE created_at < CURRENT_TIMESTAMP - INTERVAL '7 days' ORDER BY created_at LIMIT 10000
                )
                """).update();
    }

    public enum Kind { CONVERSATION, MESSAGE, RECEIPT, READ_THROUGH, EDIT, DELETE, HIDE }
    public record Change(long userId, long revision, Kind kind, long conversationId, Long messageId) {}
    public record Page(long highWater, long nextRevision, List<Change> changes) {}
}
