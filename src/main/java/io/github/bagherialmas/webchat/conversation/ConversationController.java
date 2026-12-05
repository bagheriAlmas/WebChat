package io.github.bagherialmas.webchat.conversation;

import io.github.bagherialmas.webchat.auth.AuthenticationService;
import io.github.bagherialmas.webchat.presence.PresenceRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/conversations")
class ConversationController {
    private final ConversationService conversations;
    private final PresenceRegistry presence;

    ConversationController(ConversationService conversations, PresenceRegistry presence) {
        this.conversations = conversations;
        this.presence = presence;
    }

    @PostMapping View create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody PrivateConversation input) {
        long viewer = AuthenticationService.userId(jwt);
        return view(viewer, conversations.create(viewer, input.userId()));
    }

    @GetMapping List<View> list(@AuthenticationPrincipal Jwt jwt,
                                @RequestParam(required = false) OffsetDateTime before,
                                @RequestParam(required = false) Long beforeId,
                                @RequestParam(defaultValue = "30") int limit) {
        long viewer = AuthenticationService.userId(jwt);
        var summaries = conversations.list(viewer, before, beforeId, limit);
        var states = presence.states(viewer, summaries.stream().map(ConversationRepository.Summary::peerId).toList());
        return summaries.stream().map(summary -> new View(summary, states.get(summary.peerId()))).toList();
    }

    @GetMapping("/{id}") View detail(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        long viewer = AuthenticationService.userId(jwt);
        return view(viewer, conversations.detail(viewer, id));
    }

    private View view(long viewer, ConversationRepository.Summary summary) {
        return new View(summary, presence.states(viewer, List.of(summary.peerId())).get(summary.peerId()));
    }

    record PrivateConversation(@Positive long userId) {}
    record View(ConversationRepository.Summary conversation, PresenceRegistry.State presence) {}
}
