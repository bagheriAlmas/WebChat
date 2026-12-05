package io.github.bagherialmas.webchat.presence;

import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.conversation.ConversationRepository;
import io.github.bagherialmas.webchat.user.UserService;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
public class TypingService {
    private final ConversationRepository conversations;
    private final SimpMessagingTemplate broker;
    private final long timeout;
    private final Map<String, Typing> sessions = new HashMap<>();

    TypingService(ConversationRepository conversations, SimpMessagingTemplate broker,
                  @Value("${webchat.websocket.typing-timeout-seconds:5}") long seconds) {
        this.conversations = conversations;
        this.broker = broker;
        this.timeout = TimeUnit.SECONDS.toNanos(seconds);
    }

    @org.springframework.transaction.annotation.Transactional
    public void update(long user, String sessionId, long conversation, boolean typing) {
        long peer = conversations.peer(conversation, user).orElseThrow(() -> ApiFailure.missing("CONVERSATION_NOT_FOUND"));
        conversations.lockPair(user, peer);
        boolean allowed = !conversations.blocked(user, peer) && conversations.active(peer);
        synchronized (sessions) {
            Typing current = sessions.get(sessionId);
            if (!allowed || !typing || (current != null && current.conversation() != conversation)) {
                if (current != null && (typing || current.conversation() == conversation)) clear(sessionId);
            }
            if (!allowed) throw ApiFailure.forbidden("INTERACTION_BLOCKED");
            if (!typing) return;
            long now = System.nanoTime();
            if (current != null && current.conversation() == conversation
                    && now - current.updatedAt() < TimeUnit.SECONDS.toNanos(1)) return;
            boolean first = !any(user, conversation);
            sessions.put(sessionId, new Typing(user, peer, conversation, now));
            if (first) send(peer, user, conversation, true);
        }
    }

    @EventListener
    void disconnected(PresenceRegistry.Disconnected event) {
        synchronized (sessions) { clear(event.sessionId()); }
    }

    @TransactionalEventListener
    void blocked(UserService.BlockChanged event) {
        synchronized (sessions) {
            sessions.entrySet().removeIf(entry -> {
                Typing typing = entry.getValue();
                return (typing.user() == event.userId() && typing.peer() == event.peerId())
                        || (typing.user() == event.peerId() && typing.peer() == event.userId());
            });
        }
    }

    @Scheduled(fixedDelay = 1000)
    void expire() {
        synchronized (sessions) {
            long now = System.nanoTime();
            sessions.entrySet().stream().filter(entry -> now - entry.getValue().updatedAt() >= timeout)
                    .map(Map.Entry::getKey).toList().forEach(this::clear);
        }
    }

    private boolean any(long user, long conversation) {
        return sessions.values().stream().anyMatch(typing -> typing.user() == user && typing.conversation() == conversation);
    }

    private void clear(String session) {
        Typing removed = sessions.remove(session);
        if (removed != null && !any(removed.user(), removed.conversation())
                && !conversations.blocked(removed.user(), removed.peer())) {
            send(removed.peer(), removed.user(), removed.conversation(), false);
        }
    }

    private void send(long peer, long user, long conversation, boolean started) {
        broker.convertAndSendToUser(Long.toString(peer), "/queue/typing",
                new Event(user, conversation, started ? "TYPING_STARTED" : "TYPING_STOPPED"));
    }

    private record Typing(long user, long peer, long conversation, long updatedAt) {}
    record Event(long userId, long conversationId, String type) {}
}
