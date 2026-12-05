package io.github.bagherialmas.webchat.message;

import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.common.RateLimits;
import io.github.bagherialmas.webchat.conversation.ConversationRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;

@Service
class AttachmentService {
    private static final Logger LOG = LoggerFactory.getLogger(AttachmentService.class);
    private final Path directory;
    private final Path staging;
    private final long maxBytes;
    private final JdbcClient jdbc;
    private final ConversationRepository conversations;
    private final TransactionTemplate transactions;
    private final RateLimits limits;

    AttachmentService(@Value("${webchat.attachments.directory}") String directory,
                      @Value("${spring.servlet.multipart.max-file-size}") String maxSize,
                      JdbcClient jdbc, ConversationRepository conversations,
                      TransactionTemplate transactions, RateLimits limits) {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
        this.staging = this.directory.resolve(".staging");
        this.maxBytes = DataSize.parse(maxSize).toBytes();
        this.jdbc = jdbc;
        this.conversations = conversations;
        this.transactions = transactions;
        this.limits = limits;
    }

    AttachmentView upload(long user, long conversation, MultipartFile file) {
        checkInteraction(user, conversation, false);
        limits.check("attachment-upload:" + user, 20, 60);
        if (file.isEmpty()) throw ApiFailure.invalid("EMPTY_ATTACHMENT");
        if (file.getSize() > maxBytes) throw new ApiFailure(HttpStatus.PAYLOAD_TOO_LARGE, "ATTACHMENT_TOO_LARGE");

        UUID id = UUID.randomUUID();
        Path staged = null;
        Path destination = path(id);
        try {
            if (staging.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createDirectories(staging,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectories(staging);
            }
            staged = Files.createTempFile(staging, ".upload-", ".tmp");
            try (var input = file.getInputStream(); var output = Files.newOutputStream(staged)) {
                input.transferTo(output);
            }
            long size = Files.size(staged);
            if (size == 0) throw ApiFailure.invalid("EMPTY_ATTACHMENT");
            if (size > maxBytes) throw new ApiFailure(HttpStatus.PAYLOAD_TOO_LARGE, "ATTACHMENT_TOO_LARGE");
            AttachmentMedia media;
            try (var input = Files.newInputStream(staged)) {
                media = AttachmentMedia.detect(input.readNBytes(65536));
            }
            String filename = filename(file.getOriginalFilename());
            var view = transactions.execute(status -> {
                checkInteraction(user, conversation, true);
                jdbc.sql("""
                        INSERT INTO message_attachments(id, conversation_id, uploader_id, filename, media_type, kind, size_bytes)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """).params(id, conversation, user, filename, media.type(), media.kind(), size).update();
                return new AttachmentView(id, filename, media.type(), media.kind(), size);
            });
            // A crash before publishing the blob leaves an expiring upload row rather than an orphaned final file.
            Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE);
            return view;
        } catch (IOException storageFailure) {
            LOG.warn("attachment_storage_failed attachmentId={} exceptionType={}", id,
                    storageFailure.getClass().getSimpleName());
            throw new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, "ATTACHMENT_STORAGE_UNAVAILABLE");
        } finally {
            if (staged != null) removeQuietly(staged);
        }
    }

    private void checkInteraction(long user, long conversation, boolean lock) {
        long peer = conversations.peer(conversation, user)
                .orElseThrow(() -> ApiFailure.missing("CONVERSATION_NOT_FOUND"));
        if (lock) conversations.lockPair(user, peer);
        if (conversations.blocked(user, peer) || !conversations.active(peer)) {
            throw ApiFailure.forbidden("INTERACTION_BLOCKED");
        }
    }

    String claimableKind(long user, long conversation, UUID attachment) {
        String kind = jdbc.sql("""
                SELECT kind FROM message_attachments
                WHERE id = ? AND conversation_id = ? AND uploader_id = ? AND message_id IS NULL
                  AND purge_at > statement_timestamp() FOR UPDATE
                """).params(attachment, conversation, user).query(String.class).optional()
                .orElseThrow(() -> ApiFailure.missing("ATTACHMENT_NOT_AVAILABLE"));
        if (!Files.isRegularFile(path(attachment), LinkOption.NOFOLLOW_LINKS)) {
            throw ApiFailure.missing("ATTACHMENT_NOT_AVAILABLE");
        }
        return kind;
    }

    void attach(UUID id, long message) {
        jdbc.sql("UPDATE message_attachments SET message_id = ?, purge_at = NULL WHERE id = ?")
                .params(message, id).update();
    }

    void schedulePurge(long message) {
        jdbc.sql("UPDATE message_attachments SET purge_at = statement_timestamp() WHERE message_id = ?")
                .param(message).update();
    }

    Download download(long user, long conversation, UUID attachment) {
        var metadata = jdbc.sql("""
                SELECT a.id, a.filename, a.media_type, a.kind, a.size_bytes
                FROM message_attachments a JOIN messages m ON m.id = a.message_id
                JOIN conversation_members cm ON cm.conversation_id = a.conversation_id AND cm.user_id = :user
                WHERE a.id = :id AND a.conversation_id = :conversation AND m.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM message_user_visibility h WHERE h.message_id = m.id AND h.user_id = :user)
                """).param("user", user).param("id", attachment).param("conversation", conversation)
                .query(AttachmentView.class).optional().orElseThrow(() -> ApiFailure.missing("ATTACHMENT_NOT_AVAILABLE"));
        Path file = path(attachment);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw ApiFailure.missing("ATTACHMENT_NOT_AVAILABLE");
        return new Download(metadata, new FileSystemResource(file));
    }

    @Scheduled(fixedDelayString = "${webchat.attachments.cleanup-interval-ms:60000}")
    void purge() {
        transactions.executeWithoutResult(status -> {
            var ids = jdbc.sql("""
                    SELECT id FROM message_attachments WHERE purge_at <= statement_timestamp()
                    ORDER BY purge_at LIMIT 100 FOR UPDATE SKIP LOCKED
                    """).query(UUID.class).list();
            for (UUID id : ids) {
                if (removeQuietly(path(id))) jdbc.sql("DELETE FROM message_attachments WHERE id = ?").param(id).update();
            }
        });
    }

    @Scheduled(fixedDelay = 3600000)
    void purgeAbandonedStagingFiles() {
        if (!Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) return;
        Instant cutoff = Instant.now().minus(Duration.ofHours(24));
        try (var files = Files.newDirectoryStream(staging, ".upload-*.tmp")) {
            for (Path file : files) {
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) {
                    removeQuietly(file);
                }
            }
        } catch (IOException failure) {
            LOG.warn("attachment_staging_cleanup_failed exceptionType={}", failure.getClass().getSimpleName());
        }
    }

    private boolean removeQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
            return true;
        } catch (IOException failure) {
            LOG.warn("attachment_cleanup_failed storageKey={} exceptionType={}", file.getFileName(),
                    failure.getClass().getSimpleName());
            return false;
        }
    }

    private Path path(UUID id) { return directory.resolve(id.toString()); }

    private String filename(String original) {
        if (original == null) return "attachment";
        String name = original.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cc}\\p{Cf}]", "").strip();
        if (name.isBlank() || name.equals(".") || name.equals("..")) return "attachment";
        return name.codePointCount(0, name.length()) > 200 ? name.substring(0, name.offsetByCodePoints(0, 200)) : name;
    }

    record Download(AttachmentView metadata, FileSystemResource resource) {}
}
