package io.github.bagherialmas.webchat.conversation;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ConversationRepository {
    private static final String SUMMARY = """
            SELECT c.id, u.id AS peer_id, u.username, u.display_name, u.avatar_url, u.bio,
                   last_message.id AS latest_message_id, last_message.content AS latest_content,
                   COALESCE(last_message.created_at, c.created_at) AS activity_at,
                   (SELECT count(*) FROM message_receipts r JOIN messages m ON m.id = r.message_id
                    WHERE m.conversation_id = c.id AND r.user_id = :viewer AND r.read_at IS NULL
                      AND m.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM message_user_visibility h
                          WHERE h.message_id = m.id AND h.user_id = :viewer)) AS unread
            FROM conversation_members cm JOIN conversations c ON c.id = cm.conversation_id
            JOIN conversation_members peer ON peer.conversation_id = c.id AND peer.user_id <> :viewer
            JOIN users u ON u.id = peer.user_id
            LEFT JOIN LATERAL (
                SELECT m.id, COALESCE(NULLIF(m.content, ''), a.filename) AS content, m.created_at FROM messages m
                LEFT JOIN message_attachments a ON a.message_id = m.id
                WHERE m.conversation_id = c.id AND m.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM message_user_visibility h
                                  WHERE h.message_id = m.id AND h.user_id = :viewer)
                ORDER BY m.sequence_number DESC LIMIT 1
            ) last_message ON true
            WHERE cm.user_id = :viewer
            """;

    private final JdbcClient jdbc;

    ConversationRepository(JdbcClient jdbc) { this.jdbc = jdbc; }

    public void lockPair(long a, long b) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(Math.min(a, b) + ":" + Math.max(a, b)).query((rs, i) -> true).single();
    }

    Optional<Long> privateId(long a, long b) {
        return jdbc.sql("SELECT conversation_id FROM private_conversation_pairs WHERE first_user_id = ? AND second_user_id = ?")
                .params(Math.min(a, b), Math.max(a, b)).query(Long.class).optional();
    }

    long insert(long a, long b) {
        long id = jdbc.sql("INSERT INTO conversations(type) VALUES ('PRIVATE') RETURNING id").query(Long.class).single();
        jdbc.sql("INSERT INTO conversation_members(conversation_id, user_id) VALUES (?, ?), (?, ?)")
                .params(id, a, id, b).update();
        jdbc.sql("INSERT INTO private_conversation_pairs(conversation_id, first_user_id, second_user_id) VALUES (?, ?, ?)")
                .params(id, Math.min(a, b), Math.max(a, b)).update();
        return id;
    }

    public Optional<Long> peer(long conversation, long viewer) {
        return jdbc.sql("""
                SELECT peer.user_id FROM conversation_members member
                JOIN conversation_members peer ON peer.conversation_id = member.conversation_id
                WHERE member.conversation_id = ? AND member.user_id = ? AND peer.user_id <> ?
                """).params(conversation, viewer, viewer).query(Long.class).optional();
    }

    public boolean blocked(long a, long b) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM blocked_users WHERE (blocker_id = ? AND blocked_id = ?)
                    OR (blocker_id = ? AND blocked_id = ?))
                """).params(a, b, b, a).query(Boolean.class).single();
    }

    public boolean active(long user) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM users WHERE id = ? AND is_active)")
                .param(user).query(Boolean.class).single();
    }

    public List<Long> visiblePeers(long user, long after) {
        return jdbc.sql("""
                SELECT peer.user_id FROM conversation_members member
                JOIN conversation_members peer ON peer.conversation_id = member.conversation_id
                JOIN users u ON u.id = peer.user_id AND u.is_active
                WHERE member.user_id = :user AND peer.user_id <> :user AND peer.user_id > :after AND NOT EXISTS (
                    SELECT 1 FROM blocked_users b WHERE (b.blocker_id = :user AND b.blocked_id = peer.user_id)
                        OR (b.blocked_id = :user AND b.blocker_id = peer.user_id))
                ORDER BY peer.user_id LIMIT 100
                """).param("user", user).param("after", after).query(Long.class).list();
    }

    Optional<Summary> detail(long viewer, long conversation) {
        return jdbc.sql(SUMMARY + " AND c.id = :conversation")
                .param("viewer", viewer).param("conversation", conversation).query(Summary.class).optional();
    }

    List<Summary> list(long viewer, OffsetDateTime before, long beforeId, int limit) {
        String cursor = before == null ? "" : """
                 AND (COALESCE(last_message.created_at, c.created_at), c.id) < (:before, :beforeId)
                """;
        var query = jdbc.sql(SUMMARY + cursor + " ORDER BY activity_at DESC, c.id DESC LIMIT :limit")
                .param("viewer", viewer).param("limit", limit);
        if (before != null) query.param("before", before).param("beforeId", beforeId);
        return query.query(Summary.class).list();
    }

    public record Summary(long id, long peerId, String username, String displayName, String avatarUrl, String bio,
                          Long latestMessageId, String latestContent, OffsetDateTime activityAt, long unread) {}
}
