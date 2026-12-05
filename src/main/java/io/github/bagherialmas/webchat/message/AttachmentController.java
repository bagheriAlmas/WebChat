package io.github.bagherialmas.webchat.message;

import io.github.bagherialmas.webchat.auth.AuthenticationService;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/conversations/{conversationId}/attachments")
class AttachmentController {
    private final AttachmentService attachments;

    AttachmentController(AttachmentService attachments) {
        this.attachments = attachments;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    AttachmentView upload(@AuthenticationPrincipal Jwt jwt, @PathVariable long conversationId,
                          @RequestPart("file") MultipartFile file) {
        return attachments.upload(AuthenticationService.userId(jwt), conversationId, file);
    }

    @GetMapping("/{id}")
    ResponseEntity<Resource> download(@AuthenticationPrincipal Jwt jwt, @PathVariable long conversationId,
                                      @PathVariable UUID id, @RequestParam(defaultValue = "false") boolean download) {
        var item = attachments.download(AuthenticationService.userId(jwt), conversationId, id);
        var metadata = item.metadata();
        boolean save = download || metadata.kind().equals("FILE");
        var disposition = (save ? ContentDisposition.attachment() : ContentDisposition.inline())
                .filename(metadata.filename(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(save ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(metadata.mediaType()))
                .body(item.resource());
    }
}
