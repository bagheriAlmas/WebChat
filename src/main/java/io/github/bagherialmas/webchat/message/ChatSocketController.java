package io.github.bagherialmas.webchat.message;

import io.github.bagherialmas.webchat.sync.ChangeLog;

import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.common.RateLimits;
import io.github.bagherialmas.webchat.presence.TypingService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.messaging.handler.annotation.*;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.event.TransactionalEventListener;

@Controller
class ChatSocketController {
    private static final Logger LOG = LoggerFactory.getLogger(ChatSocketController.class);
    private final MessageService messages;
    private final TypingService typing;
    private final SimpMessagingTemplate broker;
    private final RateLimits limits;
    private final MeterRegistry metrics;
    private final Validator validator;

    ChatSocketController(MessageService messages, TypingService typing, SimpMessagingTemplate broker,
                         RateLimits limits, MeterRegistry metrics, Validator validator) {
        this.messages = messages;
        this.typing = typing;
        this.broker = broker;
        this.limits = limits;
        this.metrics = metrics;
        this.validator = validator;
    }

    @MessageMapping("/chat.send")
    void send(Principal principal, Send command) {
        run(principal, command.correlationId(), command, user -> metrics.timer("chat.message.submit").record(() -> {
            var sent = messages.send(user, new MessageService.Send(command.conversationId(), command.clientMessageId(),
                    command.content(), command.replyToMessageId(), command.attachmentId()));
            metrics.counter("chat.message.submissions").increment();
            LOG.atDebug().addKeyValue("userId", user).addKeyValue("conversationId", sent.conversationId())
                    .addKeyValue("messageId", sent.id()).addKeyValue("clientMessageId", sent.clientMessageId())
                    .addKeyValue("correlationId", command.correlationId()).log("chat_submission_committed");
            publish(user, "/queue/message-status", new Submission(command.correlationId(), "SENT", sent));
        }));
    }

    @MessageMapping("/chat.delivered")
    void delivered(Principal principal, Delivery command) {
        run(principal, command.correlationId(), command, user ->
                metrics.timer("chat.delivery.ack.processing").record(() ->
                        messages.acknowledge(user, command.conversationId(), command.messageIds(), false)));
    }

    @MessageMapping("/chat.read")
    void read(Principal principal, Read command) {
        run(principal, command.correlationId(), command, user -> {
            if ((command.messageIds() == null) == (command.throughSequence() == null)) {
                throw ApiFailure.invalid("INVALID_READ_TARGET");
            }
            if (command.throughSequence() != null) messages.readThrough(user, command.conversationId(), command.throughSequence());
            else messages.acknowledge(user, command.conversationId(), command.messageIds(), true);
        });
    }

    @MessageMapping("/chat.edit")
    void edit(Principal principal, Edit command) {
        run(principal, command.correlationId(), command, user ->
                messages.edit(user, command.conversationId(), command.messageId(), command.content()));
    }

    @MessageMapping("/chat.delete")
    void delete(Principal principal, Delete command) {
        run(principal, command.correlationId(), command, user ->
                messages.delete(user, command.conversationId(), command.messageId(), command.mode()));
    }

    @MessageMapping("/chat.typing")
    void typing(Principal principal, Typing command, SimpMessageHeaderAccessor headers) {
        run(principal, command.correlationId(), command, user ->
                typing.update(user, headers.getSessionId(), command.conversationId(), command.typing()));
    }

    @MessageExceptionHandler
    @SendToUser(value = "/queue/errors", broadcast = false)
    Error invalid(Exception failure) {
        if (!(failure instanceof org.springframework.messaging.converter.MessageConversionException)
                && !(failure instanceof org.springframework.messaging.handler.invocation.MethodArgumentResolutionException)) {
            LOG.error("stomp_command_failure exceptionType={}", failure.getClass().getSimpleName());
        }
        return new Error(null, "INVALID_REQUEST");
    }

    @TransactionalEventListener
    void committed(ChangeLog.Change change) {
        String destination = switch (change.kind()) {
            case MESSAGE -> "/queue/messages";
            case RECEIPT, READ_THROUGH -> "/queue/message-status";
            default -> "/queue/message-events";
        };
        try {
            publish(change.userId(), destination, new LiveChange(change.userId(), change.revision(), change.kind(),
                    change.conversationId(), change.messageId(), messages.liveView(change)));
        } catch (RuntimeException failure) {
            metrics.counter("chat.event.publish.failures").increment();
            LOG.warn("chat_event_publish_failed userId={} conversationId={} messageId={} revision={}",
                    change.userId(), change.conversationId(), change.messageId(), change.revision());
        }
    }

    private void run(Principal principal, UUID correlation, Object command, Consumer<Long> action) {
        long user = Long.parseLong(principal.getName());
        try {
            limits.check("chat:" + user, 120, 60);
            if (!validator.validate(command).isEmpty()) throw ApiFailure.invalid("INVALID_REQUEST");
            action.accept(user);
        } catch (ApiFailure failure) {
            metrics.counter("chat.command.failures", "code", failure.code()).increment();
            publish(user, "/queue/errors", new Error(correlation, failure.code()));
        } catch (DataAccessException failure) {
            LOG.warn("chat_transaction_failed userId={} correlationId={} exceptionType={}",
                    user, correlation, failure.getClass().getSimpleName());
            publish(user, "/queue/errors", new Error(correlation, "TRANSACTION_CONFLICT"));
        }
    }

    private void publish(long user, String destination, Object event) {
        broker.convertAndSendToUser(Long.toString(user), destination, event);
    }

    record Send(@NotNull UUID correlationId, @Positive long conversationId, @NotNull UUID clientMessageId,
                @Size(max = 4000) String content, @Positive Long replyToMessageId, UUID attachmentId) {}
    record Delivery(@NotNull UUID correlationId, @Positive long conversationId,
                    @NotEmpty @Size(max = 100) List<@NotNull @Positive Long> messageIds) {}
    record Read(@NotNull UUID correlationId, @Positive long conversationId,
                @Size(min = 1, max = 100) List<@NotNull @Positive Long> messageIds, @Positive Long throughSequence) {}
    record Edit(@NotNull UUID correlationId, @Positive long conversationId, @Positive long messageId,
                @NotNull @Size(max = 4000) String content) {}
    record Delete(@NotNull UUID correlationId, @Positive long conversationId, @Positive long messageId,
                  @NotNull MessageService.DeleteMode mode) {}
    record Typing(@NotNull UUID correlationId, @Positive long conversationId, boolean typing) {}
    record Error(UUID correlationId, String code) {}
    record LiveChange(long userId, long revision, ChangeLog.Kind kind, long conversationId, Long messageId,
                      MessageView message) {}
    record Submission(UUID correlationId, String status, MessageService.Sent submission) {}
}
