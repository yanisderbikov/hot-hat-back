package ru.hothat.media.store;

import org.junit.jupiter.api.Test;
import ru.hothat.common.identity.LegacyIdBridge;
import ru.hothat.config.ApiException;
import ru.hothat.media.domain.MemeAssetKey;
import ru.hothat.media.usecase.MemeTransfer;

import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ru.hothat.media.domain.MemeAssetKind.VIDEO;

class MemeTransferTest {
    private final String uid = "player", id = "meme-123456", type = "video/mp4";
    private final String key = MemeAssetKey.of("ru", uid, id, VIDEO, "mp4");
    private final Instant now = Instant.parse("2026-12-31T00:00:00Z");
    private final Memes cards = mock(Memes.class);
    private final MemeAssets assets = mock(MemeAssets.class);
    private final LegacyIdBridge ids = mock(LegacyIdBridge.class);
    private final MemeFileStorage files = mock(MemeFileStorage.class);
    private final MemeStore store = new MemeStore(cards, assets, ids);
    private final MemeTransfer transfer = new MemeTransfer(store, files, Clock.fixed(now, ZoneOffset.UTC));
    private final Meme meme = Meme.builder().id(UUID.randomUUID()).ownerPlayerId(UUID.randomUUID()).status(Meme.DRAFT).build();
    private final MemeAsset video = MemeAsset.builder().state(MemeAsset.PENDING).storageKey(key).contentType(type)
            .sizeBytes(3L).uploadExpiresAt(now.plusSeconds(60)).build();

    MemeTransferTest() {
        when(ids.playerId(uid)).thenReturn(meme.getOwnerPlayerId());
        when(cards.findBySlug(id)).thenReturn(Optional.of(meme));
        when(assets.findById(any(MemeAssetId.class))).thenReturn(Optional.of(video));
    }

    @Test void acceptsExactBodyEvenWithoutContentLength() throws Exception {
        byte[] body = {1, 2, 3};
        transfer.upload(uid, id, VIDEO, type, -1, new ByteArrayInputStream(body));
        verify(files).put(key, body, type);
    }

    @Test void rejectsForeignExpiredAndPublishedUploads() {
        assertThrows(ApiException.class, () -> store.pendingUpload("other", id, VIDEO, now));
        assertThrows(ApiException.class, () -> store.pendingUpload(uid, id, VIDEO, now.plusSeconds(60)));
        assertThrows(ApiException.class, () -> store.reserveUpload(id, "other", "ru", VIDEO, key, type, 3, now));
        meme.setStatus(Meme.ACTIVE);
        assertThrows(ApiException.class, () -> store.pendingUpload(uid, id, VIDEO, now));
        assertThrows(ApiException.class, () -> store.reserveUpload(id, uid, "ru", VIDEO, key, type, 3, now));
        verifyNoInteractions(files);
    }

    @Test void rejectsWrongTypeSizeAndKeyBeforeWriting() {
        for (int n : new int[]{2, 4}) {
            assertThrows(ApiException.class, () -> transfer.upload(uid, id, VIDEO, type, -1, new ByteArrayInputStream(new byte[n])));
        }
        assertThrows(ApiException.class, () -> transfer.upload(uid, id, VIDEO, "video/webm", 3, null));
        assertThrows(ApiException.class, () -> transfer.upload(uid, id, VIDEO, type, 4, null));
        video.setStorageKey(MemeAssetKey.of("ru", "other", id, VIDEO, "mp4"));
        assertThrows(ApiException.class, () -> transfer.upload(uid, id, VIDEO, type, 3, null));
        verifyNoInteractions(files);
    }

    @Test void unknownMediaIsNotPublic() {
        assertThrows(ApiException.class, () -> transfer.download("meme-unknown", VIDEO));
        verifyNoInteractions(files);
    }
}
