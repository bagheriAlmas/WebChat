package io.github.bagherialmas.webchat.presence;

import io.github.bagherialmas.webchat.conversation.ConversationRepository;
import io.github.bagherialmas.webchat.auth.AuthenticationService;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.event.TransactionalEventListener;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

@Component
class PresenceEvents {
    private final ConversationRepository conversations;
    private final SimpMessagingTemplate broker;
    private final PresenceRegistry registry;
    private final TaskScheduler scheduler;

    PresenceEvents(ConversationRepository conversations, SimpMessagingTemplate broker,
                   MeterRegistry metrics, PresenceRegistry registry, @Qualifier("chatHeartbeat") TaskScheduler scheduler) {
        this.conversations = conversations;
        this.broker = broker;
        this.registry = registry;
        this.scheduler = scheduler;
        metrics.gauge("chat.websocket.connections", registry, PresenceRegistry::connections);
        metrics.gauge("chat.presence.online", registry, PresenceRegistry::onlineUsers);
    }

    @TransactionalEventListener(fallbackExecution = true)
    void revoked(AuthenticationService.SessionRevoked event) {
        String family = event.sessionId().toString();
        registry.markFamilyRevoked(family);
        scheduler.schedule(() -> registry.closeFamily(family), Instant.now());
    }

    @EventListener void transition(PresenceRegistry.Transition transition) {
        long after = 0;
        while (true) {
            var peers = conversations.visiblePeers(transition.userId(), after);
            for (long peer : peers) broker.convertAndSendToUser(Long.toString(peer), "/queue/presence", transition);
            if (peers.size() < 100) return;
            after = peers.getLast();
        }
    }
}
