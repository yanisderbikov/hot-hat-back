package ru.hothat.media.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.hothat.config.ApiException;
import ru.hothat.media.domain.MemeAssetKey;
import ru.hothat.media.domain.MemeAssetKind;
import ru.hothat.media.domain.MemeAssetLimits;
import ru.hothat.media.store.MemeFileStorage;
import ru.hothat.media.store.MemeStore;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;

/** Резервный путь для устройств без прямого доступа к хранилищу. */
@Component
@RequiredArgsConstructor
public class MemeTransfer {
    private final MemeStore memes;
    private final MemeFileStorage files;
    private final Clock clock;

    private static int limit(MemeAssetKind kind) {
        return Math.toIntExact(kind == MemeAssetKind.VIDEO
                ? MemeAssetLimits.MAX_VIDEO_BYTES : MemeAssetLimits.MAX_POSTER_BYTES);
    }

    public void upload(String uid, String id, MemeAssetKind kind, String type, long length,
                       InputStream input) throws IOException {
        var ticket = memes.pendingUpload(uid, id, kind, clock.instant());
        String key = MemeAssetKey.requireAssetOf(ticket.storageKey(), uid, id, kind);
        if (!ticket.contentType().equalsIgnoreCase(type) || !MemeAssetKey.mimeOf(key, kind).equalsIgnoreCase(type)) {
            throw ApiException.of("MEME_MIME_INVALID", 415);
        }
        long expected = ticket.sizeBytes();
        if (expected <= 0 || expected > limit(kind) || (length >= 0 && length != expected)) {
            throw ApiException.of("MEME_SIZE_INVALID", 413);
        }
        byte[] bytes = input.readNBytes((int) expected + 1);
        if (bytes.length != expected) {
            throw ApiException.of("MEME_SIZE_INVALID", 400);
        }
        // A slow request can outlive its draft or a replacement ticket.
        if (!ticket.equals(memes.pendingUpload(uid, id, kind, clock.instant()))) {
            throw ApiException.of("MEME_UPLOAD_CHANGED", 409);
        }
        files.put(key, bytes, ticket.contentType());
    }

    public record Download(byte[] bytes, String type) {}

    public Download download(String id, MemeAssetKind kind) throws IOException {
        var card = memes.find(id).filter(MemeStore.Card::active)
                .orElseThrow(() -> ApiException.of("MEME_NOT_FOUND", 404));
        var asset = kind == MemeAssetKind.VIDEO ? card.video() : card.poster();
        if (asset == null || !asset.ready() || asset.sizeBytes() > limit(kind)) {
            throw ApiException.of("MEME_NOT_FOUND", 404);
        }
        String key = MemeAssetKey.require(asset.storageKey());
        String type = MemeAssetKey.mimeOf(key, kind);
        return new Download(files.readLimited(key, limit(kind)), type);
    }
}
