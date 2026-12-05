package io.github.bagherialmas.webchat.user;

import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.conversation.ConversationRepository;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {
    private static final String PUBLIC = "SELECT u.id, u.username, u.display_name, u.avatar_url, u.bio FROM users u";
    private final JdbcClient jdbc;
    private final ConversationRepository conversations;
    private final ApplicationEventPublisher events;

    UserService(JdbcClient jdbc, ConversationRepository conversations, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.conversations = conversations;
        this.events = events;
    }

    Profile me(long user) {
        return jdbc.sql("SELECT id, username, email, display_name, avatar_url, bio FROM users WHERE id = ?")
                .param(user).query(Profile.class).single();
    }

    @Transactional
    public Profile update(long user, String name, String avatar, String bio) {
        if (avatar != null && !avatar.isBlank()) {
            try {
                URI uri = URI.create(avatar);
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                    throw ApiFailure.invalid("INVALID_AVATAR_URL");
                }
            } catch (IllegalArgumentException failure) {
                throw ApiFailure.invalid("INVALID_AVATAR_URL");
            }
        }
        jdbc.sql("""
                UPDATE users SET display_name = ?, avatar_url = ?, bio = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?
                """).params(Arrays.asList(name.strip(), avatar == null || avatar.isBlank() ? null : avatar, bio, user)).update();
        return me(user);
    }

    List<PublicProfile> search(long user, String q, long after, int limit) {
        String term = q.strip().toLowerCase(Locale.ROOT);
        if (term.length() < 2 || term.length() > 80 || after < 0 || limit < 1 || limit > 30) {
            throw ApiFailure.invalid("INVALID_SEARCH_TERM");
        }
        String prefix = term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        return jdbc.sql(PUBLIC + """
                 WHERE u.is_active AND u.id > :after AND u.id <> :viewer
                  AND (u.username LIKE :prefix OR strpos(lower(u.display_name), :term) > 0)
                  AND NOT EXISTS (SELECT 1 FROM blocked_users b
                      WHERE (b.blocker_id = :viewer AND b.blocked_id = u.id)
                         OR (b.blocked_id = :viewer AND b.blocker_id = u.id))
                 ORDER BY u.id LIMIT :limit
                """).param("after", after).param("viewer", user).param("prefix", prefix)
                .param("term", term).param("limit", limit).query(PublicProfile.class).list();
    }

    List<PublicProfile> blocks(long user, long after, int limit) {
        if (after < 0 || limit < 1 || limit > 100) throw ApiFailure.invalid("INVALID_CURSOR");
        return jdbc.sql(PUBLIC + """
                 JOIN blocked_users b ON b.blocked_id = u.id
                 WHERE b.blocker_id = ? AND u.id > ? ORDER BY u.id LIMIT ?
                """).params(user, after, limit).query(PublicProfile.class).list();
    }

    @Transactional
    public void block(long user, long peer, boolean block) {
        if (user == peer) throw ApiFailure.invalid("SELF_BLOCK");
        conversations.lockPair(user, peer);
        int updated;
        if (block) {
            if (!conversations.active(peer)) throw ApiFailure.missing("USER_NOT_FOUND");
            updated = jdbc.sql("""
                    INSERT INTO blocked_users(blocker_id, blocked_id) VALUES (?, ?)
                    ON CONFLICT (blocker_id, blocked_id) DO NOTHING
                    """).params(user, peer).update();
        } else {
            updated = jdbc.sql("DELETE FROM blocked_users WHERE blocker_id = ? AND blocked_id = ?")
                    .params(user, peer).update();
        }
        if (updated > 0) events.publishEvent(new BlockChanged(user, peer));
    }

    record Profile(long id, String username, String email, String displayName, String avatarUrl, String bio) {}
    record PublicProfile(long id, String username, String displayName, String avatarUrl, String bio) {}
    public record BlockChanged(long userId, long peerId) {}
}
