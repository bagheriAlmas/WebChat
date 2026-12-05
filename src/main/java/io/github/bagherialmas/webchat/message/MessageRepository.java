package io.github.bagherialmas.webchat.message;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class MessageRepository {
    private static final String VISIBLE = """
            SELECT m.id, m.conversation_id, m.sender_id, m.client_message_id, m.type, m.sequence_number,
                   m.content, m.created_at, m.updated_at, m.edited_at, m.deleted_at,
                   CASE WHEN m.deleted_at IS NULL THEN m.reply_to_message_id END AS reply_to_message_id,
                   CASE WHEN m.deleted_at IS NULL AND reply.deleted_at IS NULL AND NOT EXISTS (
                     SELECT 1 FROM message_user_visibility h WHERE h.message_id = reply.id AND h.user_id = :viewer
                   ) THEN left(COALESCE(NULLIF(reply.content, ''), ra.filename), 180) END AS reply_preview,
                   r.delivered_at, r.read_at, a.id AS attachment_id, a.filename, a.media_type, a.kind, a.size_bytes
            FROM messages m
            LEFT JOIN messages reply ON reply.id = m.reply_to_message_id
            LEFT JOIN message_attachments a ON a.message_id = m.id AND m.deleted_at IS NULL
            LEFT JOIN message_attachments ra ON ra.message_id = reply.id AND reply.deleted_at IS NULL
            LEFT JOIN message_receipts r ON r.message_id = m.id AND (m.sender_id = :viewer OR r.user_id = :viewer)
            WHERE NOT EXISTS (SELECT 1 FROM message_user_visibility h WHERE h.message_id = m.id AND h.user_id = :viewer)
            """;

    private final JdbcClient jdbc;

    MessageRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    Optional<Submission> submission(long user, UUID key) {
        return jdbc.sql("""
                SELECT id, conversation_id, sequence_number, created_at, submission_fingerprint
                FROM messages WHERE sender_id = ? AND client_message_id = ?
                """).params(user, key).query(Submission.class).optional();
    }

    long insert(long conversation, long sender, UUID key, String fingerprint, String content, Long reply, String kind) {
        long sequence = jdbc.sql("""
                UPDATE conversations SET last_sequence = last_sequence + 1, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? RETURNING last_sequence
                """).param(conversation).query(Long.class).single();
        return jdbc.sql("""
                INSERT INTO messages(conversation_id, sender_id, client_message_id, submission_fingerprint,
                                     content, sequence_number, reply_to_message_id, type, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, statement_timestamp(), statement_timestamp()) RETURNING id
                """).params(Arrays.asList(conversation, sender, key, fingerprint, content, sequence, reply, kind))
                .query(Long.class).single();
    }

    void recipient(long message, long user) {
        jdbc.sql("INSERT INTO message_receipts(message_id, user_id) VALUES (?, ?)").params(message, user).update();
    }

    Optional<MessageView> visible(long user, long conversation, long id) {
        return jdbc.sql(VISIBLE + " AND m.conversation_id = :conversation AND m.id = :id")
                .param("viewer", user).param("conversation", conversation).param("id", id)
                .query(this::view).optional();
    }

    List<MessageView> visible(long user, long conversation, List<Long> ids) {
        return jdbc.sql(VISIBLE + " AND m.conversation_id = :conversation AND m.id IN (:ids)")
                .param("viewer", user).param("conversation", conversation).param("ids", ids)
                .query(this::view).list();
    }

    List<MessageView> history(long user, long conversation, long before, int limit, String term) {
        String search = term == null ? "" : " AND m.deleted_at IS NULL AND (strpos(lower(m.content), lower(:term)) > 0 OR strpos(lower(a.filename), lower(:term)) > 0)";
        var query = jdbc.sql(VISIBLE + " AND m.conversation_id = :conversation AND m.sequence_number < :before"
                        + search + " ORDER BY m.sequence_number DESC LIMIT :limit")
                .param("viewer", user).param("conversation", conversation).param("before", before).param("limit", limit);
        if (term != null) query.param("term", term);
        return query.query(this::view).list();
    }

    Optional<Target> target(long conversation, long message) {
        return jdbc.sql("""
                SELECT id, sender_id, sequence_number, deleted_at, type FROM messages
                WHERE conversation_id = ? AND id = ? FOR UPDATE
                """).params(conversation, message).query(Target.class).optional();
    }

    Optional<Long> through(long conversation, long sequence) {
        return jdbc.sql("SELECT id FROM messages WHERE conversation_id = ? AND sequence_number = ?")
                .params(conversation, sequence).query(Long.class).optional();
    }

    List<Long> acknowledge(long user, long conversation, List<Long> ids, boolean read) {
        String readUpdate = read ? ", read_at = GREATEST(r.delivered_at, statement_timestamp())" : "";
        String missing = read ? "r.read_at IS NULL" : "r.delivered_at IS NULL";
        return jdbc.sql("""
                UPDATE message_receipts r SET delivered_at = COALESCE(r.delivered_at, statement_timestamp())%s
                FROM messages m WHERE r.message_id = m.id AND r.message_id IN (:messages)
                  AND r.user_id = :user AND m.conversation_id = :conversation AND m.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM message_user_visibility h
                                  WHERE h.message_id = m.id AND h.user_id = :user)
                  AND %s RETURNING r.message_id
                """.formatted(readUpdate, missing))
                .param("user", user).param("conversation", conversation).param("messages", ids)
                .query(Long.class).list().stream().sorted().toList();
    }

    long receiptCount(long user, long conversation, List<Long> ids) {
        return jdbc.sql("""
                SELECT count(*) FROM message_receipts r JOIN messages m ON m.id = r.message_id
                WHERE r.user_id = :user AND m.conversation_id = :conversation AND m.id IN (:messages)
                """).param("user", user).param("conversation", conversation).param("messages", ids)
                .query(Long.class).single();
    }

    int readThrough(long user, long conversation, long sequence) {
        return jdbc.sql("""
                UPDATE message_receipts r SET delivered_at = COALESCE(r.delivered_at, statement_timestamp()),
                  read_at = GREATEST(r.delivered_at, statement_timestamp()) FROM messages m
                WHERE r.message_id = m.id AND r.user_id = :user AND m.conversation_id = :conversation
                  AND m.sequence_number <= :sequence AND m.deleted_at IS NULL AND r.read_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM message_user_visibility h
                                  WHERE h.message_id = m.id AND h.user_id = :user)
                """).param("user", user).param("conversation", conversation).param("sequence", sequence).update();
    }

    int hide(long user, long message) {
        return jdbc.sql("""
                INSERT INTO message_user_visibility(message_id, user_id) VALUES (?, ?)
                ON CONFLICT (message_id, user_id) DO NOTHING
                """).params(message, user).update();
    }

    void edit(long message, String content) {
        jdbc.sql("""
                UPDATE messages SET content = ?, edited_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP WHERE id = ?
                """).params(content, message).update();
    }

    void delete(long message) {
        jdbc.sql("""
                UPDATE messages SET content = NULL, deleted_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP WHERE id = ?
                """).param(message).update();
    }

    long unread(long user) {
        return jdbc.sql("""
                SELECT count(*) FROM message_receipts r JOIN messages m ON m.id = r.message_id
                WHERE r.user_id = ? AND r.read_at IS NULL AND m.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM message_user_visibility h
                                  WHERE h.message_id = m.id AND h.user_id = r.user_id)
                """).param(user).query(Long.class).single();
    }

    private MessageView view(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        UUID attachmentId = row.getObject("attachment_id", UUID.class);
        var attachment = attachmentId == null ? null : new AttachmentView(attachmentId, row.getString("filename"),
                row.getString("media_type"), row.getString("kind"), row.getLong("size_bytes"));
        return new MessageView(row.getLong("id"), row.getLong("conversation_id"), row.getLong("sender_id"),
                row.getObject("client_message_id", UUID.class), row.getString("type"), row.getLong("sequence_number"),
                row.getString("content"), row.getObject("created_at", OffsetDateTime.class),
                row.getObject("updated_at", OffsetDateTime.class), row.getObject("edited_at", OffsetDateTime.class),
                row.getObject("deleted_at", OffsetDateTime.class), row.getObject("reply_to_message_id", Long.class),
                row.getString("reply_preview"), row.getObject("delivered_at", OffsetDateTime.class),
                row.getObject("read_at", OffsetDateTime.class), attachment);
    }

    record Submission(long id, long conversationId, long sequenceNumber, OffsetDateTime createdAt,
                      String submissionFingerprint) {}
    record Target(long id, long senderId, long sequenceNumber, OffsetDateTime deletedAt, String type) {}
}
