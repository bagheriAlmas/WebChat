package io.github.bagherialmas.webchat.message;

import java.time.OffsetDateTime;
import java.util.UUID;

public record MessageView(long id, long conversationId, long senderId, UUID clientMessageId, String type,
                          long sequenceNumber, String content, OffsetDateTime createdAt, OffsetDateTime updatedAt,
                          OffsetDateTime editedAt, OffsetDateTime deletedAt, Long replyToMessageId, String replyPreview,
                          OffsetDateTime deliveredAt, OffsetDateTime readAt, AttachmentView attachment) {}
