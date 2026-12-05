package io.github.bagherialmas.webchat.message;

import io.github.bagherialmas.webchat.sync.ChangeLog;

import io.github.bagherialmas.webchat.auth.AuthenticationService;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class MessageController {
    private final MessageService messages;
    private final ChangeLog changes;

    MessageController(MessageService messages, ChangeLog changes) {
        this.messages = messages;
        this.changes = changes;
    }

    @GetMapping("/conversations/{id}/messages")
    List<MessageView> history(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                              @RequestParam(defaultValue = "9223372036854775807") long beforeSequence,
                              @RequestParam(defaultValue = "30") int limit) {
        return messages.history(AuthenticationService.userId(jwt), id, beforeSequence, limit, null);
    }

    @GetMapping("/conversations/{id}/messages/search")
    List<MessageView> search(@AuthenticationPrincipal Jwt jwt, @PathVariable long id, @RequestParam String q,
                             @RequestParam(defaultValue = "9223372036854775807") long beforeSequence,
                             @RequestParam(defaultValue = "30") int limit) {
        return messages.history(AuthenticationService.userId(jwt), id, beforeSequence, limit, q);
    }

    @GetMapping("/conversations/{id}/messages/{messageId}")
    MessageView message(@AuthenticationPrincipal Jwt jwt, @PathVariable long id, @PathVariable long messageId) {
        return messages.visible(AuthenticationService.userId(jwt), id, messageId);
    }

    @GetMapping("/conversations/{id}/messages/lookup")
    List<MessageView> lookup(@AuthenticationPrincipal Jwt jwt, @PathVariable long id, @RequestParam List<Long> ids) {
        return messages.visible(AuthenticationService.userId(jwt), id, ids);
    }

    @GetMapping("/sync") ChangeLog.Page sync(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) Long after, @RequestParam(required = false) Long through,
            @RequestParam(defaultValue = "50") int limit) {
        long user = AuthenticationService.userId(jwt);
        if (after == null) {
            long high = changes.highWater(user);
            return new ChangeLog.Page(high, high, List.of());
        }
        return changes.since(user, after, through, limit);
    }

    @GetMapping("/unread-count") Unread unread(@AuthenticationPrincipal Jwt jwt) {
        return new Unread(messages.unread(AuthenticationService.userId(jwt)));
    }

    record Unread(long count) {}
}
