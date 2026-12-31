package ru.hothat.media.api;

import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.hothat.config.HotHatUser;
import ru.hothat.media.domain.MemeAssetKind;
import ru.hothat.media.usecase.MemeTransfer;

import java.io.IOException;
import java.time.Duration;

/** Internal binary transport for existing tickets and published library assets only. */
@Hidden
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v2/media")
public class MemeTransferController {
    private final MemeTransfer transfer;

    @PreAuthorize("hasRole('USER')")
    @PutMapping("/tickets/{id}/content/{kind}")
    public ResponseEntity<Void> upload(@AuthenticationPrincipal HotHatUser user, @PathVariable String id,
                                       @PathVariable MemeAssetKind kind, HttpServletRequest request) throws IOException {
        transfer.upload(user.uid(), id, kind, request.getContentType(),
                request.getContentLengthLong(), request.getInputStream());
        return ResponseEntity.noContent().build();
    }

    // Resource lets Spring serve HTTP byte ranges for seeking and Safari.
    @GetMapping("/files/library/{id}/{kind}")
    public ResponseEntity<Resource> download(@PathVariable String id,
                                             @PathVariable MemeAssetKind kind) throws IOException {
        var media = transfer.download(id, kind);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(media.type()))
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(10)).cachePrivate())
                .body(new ByteArrayResource(media.bytes()));
    }
}
