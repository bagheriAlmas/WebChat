package io.github.bagherialmas.webchat.message;

import io.github.bagherialmas.webchat.sync.ChangeLog;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import io.github.bagherialmas.webchat.auth.AuthenticationService;
import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.conversation.ConversationRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class MessageService {
    private final MessageRepository messages;
    private final ConversationRepository conversations;
    private final ChangeLog changes;
    private final AttachmentService attachments;
    private final TransactionTemplate transactions;

    MessageService(MessageRepository messages, ConversationRepository conversations, ChangeLog changes,
                   TransactionTemplate transactions, AttachmentService attachments) {
        this.messages = messages;
        this.conversations = conversations;
        this.changes = changes;
        this.transactions = transactions;
        this.attachments = attachments;
    }

    Sent send(long user, Send request) {
        String text = request.attachmentId() == null ? content(request.content()) : caption(request.content());
        String fingerprint = AuthenticationService.digest((request.attachmentId() == null ? "" : "attachment\n") + request.conversationId() + "\n" + request.replyToMessageId()
                + "\n" + text + (request.attachmentId() == null ? "" : "\nattachment:" + request.attachmentId()));
        try {
            return transactions.execute(status -> {
                long peer = lockPair(user, request.conversationId());
                var existing = messages.submission(user, request.clientMessageId());
                if (existing.isPresent()) return sent(user, request.clientMessageId(), fingerprint, existing.get());
                if (conversations.blocked(user, peer) || !conversations.active(peer)) {
                    throw ApiFailure.forbidden("INTERACTION_BLOCKED");
                }
                if (request.replyToMessageId() != null && messages.visible(user, request.conversationId(),
                        request.replyToMessageId()).filter(message -> message.deletedAt() == null).isEmpty()) {
                    throw ApiFailure.invalid("INVALID_REPLY");
                }
                String kind = request.attachmentId() == null ? "TEXT"
                        : attachments.claimableKind(user, request.conversationId(), request.attachmentId());
                long id = messages.insert(request.conversationId(), user, request.clientMessageId(),
                        fingerprint, text, request.replyToMessageId(), kind);
                if (request.attachmentId() != null) attachments.attach(request.attachmentId(), id);
                messages.recipient(id, peer);
                changes.append(request.conversationId(), id, ChangeLog.Kind.MESSAGE, user, peer);
                return sent(user, request.clientMessageId(), fingerprint,
                        messages.submission(user, request.clientMessageId()).orElseThrow());
            });
        } catch (DuplicateKeyException conflict) {
            var existing = messages.submission(user, request.clientMessageId()).orElseThrow(() -> conflict);
            return sent(user, request.clientMessageId(), fingerprint, existing);
        }
    }

    private Sent sent(long user, UUID key, String fingerprint, MessageRepository.Submission original) {
        if (!fingerprint.equals(original.submissionFingerprint())) throw ApiFailure.conflict("IDEMPOTENCY_CONFLICT");
        MessageView view = messages.visible(user, original.conversationId(), original.id()).orElse(null);
        return new Sent(key, original.id(), original.conversationId(), original.sequenceNumber(), original.createdAt(), view);
    }

    @Transactional
    public void acknowledge(long user, long conversation, List<Long> ids, boolean read) {
        long peer = lockPair(user, conversation);
        var unique = ids.stream().distinct().toList();
        if (unique.isEmpty() || unique.size() > 100) throw ApiFailure.invalid("INVALID_RECEIPT_BATCH");
        if (messages.receiptCount(user, conversation, unique) != unique.size()) {
            throw ApiFailure.missing("RECEIPT_NOT_FOUND");
        }
        var updated = messages.acknowledge(user, conversation, unique, read);
        changes.appendMessages(conversation, updated, ChangeLog.Kind.RECEIPT, user, peer);
    }

    @Transactional
    public void readThrough(long user, long conversation, long sequence) {
        long peer = lockPair(user, conversation);
        long anchor = messages.through(conversation, sequence).orElseThrow(() -> ApiFailure.invalid("INVALID_SEQUENCE"));
        if (messages.readThrough(user, conversation, sequence) > 0) {
            changes.append(conversation, anchor, ChangeLog.Kind.READ_THROUGH, user, peer);
        }
    }

    @Transactional
    public void edit(long user, long conversation, long id, String text) {
        long peer = lockPair(user, conversation);
        var target = target(conversation, id);
        if (target.senderId() != user) throw ApiFailure.forbidden("MESSAGE_OWNER_REQUIRED");
        if (target.deletedAt() != null) throw ApiFailure.conflict("MESSAGE_DELETED");
        if (conversations.blocked(user, peer)) throw ApiFailure.forbidden("INTERACTION_BLOCKED");
        messages.edit(id, target.type().equals("TEXT") ? content(text) : caption(text));
        changes.append(conversation, id, ChangeLog.Kind.EDIT, user, peer);
    }

    @Transactional
    public void delete(long user, long conversation, long id, DeleteMode mode) {
        long peer = lockPair(user, conversation);
        var target = target(conversation, id);
        if (mode == DeleteMode.DELETE_FOR_ME) {
            if (messages.hide(user, id) > 0) changes.append(conversation, id, ChangeLog.Kind.HIDE, user);
        } else {
            if (target.senderId() != user) throw ApiFailure.forbidden("MESSAGE_OWNER_REQUIRED");
            if (target.deletedAt() == null) {
                messages.delete(id);
                attachments.schedulePurge(id);
                changes.append(conversation, id, ChangeLog.Kind.DELETE, user, peer);
            }
        }
    }

    List<MessageView> history(long user, long conversation, long before, int limit, String search) {
        peer(user, conversation);
        if (limit < 1 || limit > 100 || before < 1) throw ApiFailure.invalid("INVALID_CURSOR");
        if (search != null && (search.strip().length() < 2 || search.length() > 100)) {
            throw ApiFailure.invalid("INVALID_SEARCH_TERM");
        }
        return messages.history(user, conversation, before, limit, search == null ? null : search.strip());
    }

    MessageView visible(long user, long conversation, long id) {
        peer(user, conversation);
        return messages.visible(user, conversation, id).orElseThrow(() -> ApiFailure.missing("MESSAGE_NOT_FOUND"));
    }

    List<MessageView> visible(long user, long conversation, List<Long> ids) {
        peer(user, conversation);
        if (ids.isEmpty() || ids.size() > 100 || ids.stream().anyMatch(id -> id <= 0)) {
            throw ApiFailure.invalid("INVALID_MESSAGE_IDS");
        }
        return messages.visible(user, conversation, ids);
    }

    MessageView liveView(ChangeLog.Change change) {
        if (change.messageId() == null || change.kind() == ChangeLog.Kind.HIDE
                || change.kind() == ChangeLog.Kind.RECEIPT || change.kind() == ChangeLog.Kind.READ_THROUGH) return null;
        return messages.visible(change.userId(), change.conversationId(), change.messageId()).orElse(null);
    }

    long unread(long user) { return messages.unread(user); }

    private MessageRepository.Target target(long conversation, long id) {
        return messages.target(conversation, id).orElseThrow(() -> ApiFailure.missing("MESSAGE_NOT_FOUND"));
    }

    private long peer(long user, long conversation) {
        return conversations.peer(conversation, user).orElseThrow(() -> ApiFailure.missing("CONVERSATION_NOT_FOUND"));
    }

    private long lockPair(long user, long conversation) {
        long peer = peer(user, conversation);
        conversations.lockPair(user, peer);
        return peer;
    }

    private String content(String input) {
        if (input == null || input.length() > 4000 || input.indexOf(0) >= 0
                || input.codePoints().allMatch(codePoint -> Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint))) {
            throw ApiFailure.invalid("INVALID_MESSAGE_CONTENT");
        }
        return input;
    }

    private String caption(String input) {
        if (input == null || input.isBlank()) return "";
        return content(input);
    }

    record Send(long conversationId, UUID clientMessageId, String content, Long replyToMessageId, UUID attachmentId) {}
    record Sent(UUID clientMessageId, long id, long conversationId, long sequenceNumber,
                OffsetDateTime createdAt, MessageView message) {}
    enum DeleteMode { DELETE_FOR_ME, DELETE_FOR_EVERYONE }
}
