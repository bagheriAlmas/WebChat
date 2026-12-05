package io.github.bagherialmas.webchat.message;

import java.util.UUID;

public record AttachmentView(UUID id, String filename, String mediaType, String kind, long sizeBytes) {}
