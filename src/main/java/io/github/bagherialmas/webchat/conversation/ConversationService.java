package io.github.bagherialmas.webchat.conversation;

import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.sync.ChangeLog;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ConversationService {
    private final ConversationRepository conversations;
    private final ChangeLog changes;

    ConversationService(ConversationRepository conversations, ChangeLog changes) {
        this.conversations = conversations;
        this.changes = changes;
    }

    @Transactional
    public ConversationRepository.Summary create(long viewer, long peer) {
        if (peer == viewer) throw ApiFailure.invalid("SELF_CONVERSATION");
        conversations.lockPair(viewer, peer);
        long id = conversations.privateId(viewer, peer).orElseGet(() -> {
            if (!conversations.active(peer)) throw ApiFailure.missing("USER_NOT_FOUND");
            if (conversations.blocked(viewer, peer)) throw ApiFailure.forbidden("INTERACTION_BLOCKED");
            long created = conversations.insert(viewer, peer);
            changes.append(created, null, ChangeLog.Kind.CONVERSATION, viewer, peer);
            return created;
        });
        return detail(viewer, id);
    }

    ConversationRepository.Summary detail(long viewer, long id) {
        return conversations.detail(viewer, id).orElseThrow(() -> ApiFailure.missing("CONVERSATION_NOT_FOUND"));
    }

    List<ConversationRepository.Summary> list(long viewer, OffsetDateTime before, Long beforeId, int limit) {
        if ((before == null) != (beforeId == null) || limit < 1 || limit > 100) {
            throw ApiFailure.invalid("INVALID_CURSOR");
        }
        return conversations.list(viewer, before, beforeId == null ? 0 : beforeId, limit);
    }
}
