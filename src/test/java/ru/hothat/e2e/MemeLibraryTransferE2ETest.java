package ru.hothat.e2e;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.mock.mockito.MockBean;
import ru.hothat.common.storage.ObjectStore;
import ru.hothat.e2e.support.E2ETest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Real HTTP, member accounts, tickets, publication and Postgres catalogue. Only the bucket is stubbed. */
class MemeLibraryTransferE2ETest extends E2ETest {
    @MockBean ObjectStore storage;

    @Test void memberCanPublishAndAnotherMemberCanReadButNotReplace() throws Exception {
        var owner = register("Alyona");
        var other = register("Vasya");
        var client = HttpClient.newHttpClient();
        String id = "meme-138abcdd";
        String root = "/api/v2/media";
        String origin = "http://localhost:" + port() + root;
        var body = new byte[]{11,22,33,44,55,66};
        when(storage.configured()).thenReturn(true);
        when(storage.presignPut(anyString(),any(),eq("video/mp4"))).thenReturn("https://storage.invalid/put");
        when(storage.presignGet(anyString(),any(),any(),any(),any())).thenReturn("https://storage.invalid/get");

        var ticket = api.post(root + "/tickets/video-uploads",owner.token(),
                Map.of("memeId",id,"contentType","video/mp4","sizeBytes",body.length,"divisionLanguage","ru"));
        assertThat(ticket.status()).as(ticket.raw()).isEqualTo(201);
        String key = ticket.text("/storagePath");
        var put = HttpRequest.newBuilder(URI.create(origin + "/tickets/" + id + "/content/VIDEO"))
                .header("Content-Type","video/mp4").PUT(HttpRequest.BodyPublishers.ofByteArray(body));
        var get = HttpRequest.newBuilder(URI.create(origin + "/files/library/" + id + "/VIDEO"));
        var bytes = HttpResponse.BodyHandlers.ofByteArray();
        var forbidden = put.setHeader("Authorization","Bearer " + other.token()).build();
        assertThat(client.send(forbidden,bytes).statusCode()).isEqualTo(403);
        var allowed = put.setHeader("Authorization","Bearer " + owner.token()).build();
        assertThat(client.send(allowed,bytes).statusCode()).isEqualTo(204);
        verify(storage).put(key,body,"video/mp4");
        assertThat(client.send(get.build(),bytes).statusCode()).isEqualTo(404);

        when(storage.contentLength(key)).thenReturn(Optional.of((long)body.length));
        var publication = Map.of("memeId",id,"videoPath",key,"title","Local138","importMode","file","durationMs",10000);
        for (int n=0;n<2;n++) {
            var saved = api.post(root + "/memes",owner.token(),publication);
            assertThat(saved.status()).as(saved.raw()).isEqualTo(201);
            assertThat(saved.text("/meme/id")).isEqualTo(id);
        }
        var catalog = api.get(root + "/segments?mine=false&q=Local138",other.token());
        assertThat(catalog.status()).as(catalog.raw()).isEqualTo(200);
        assertThat(catalog.text("/0/id")).isEqualTo(id);
        assertThat(catalog.body().size()).as("Повтор публикации не создаёт вторую карточку").isEqualTo(1);
        assertThat(client.send(allowed,bytes).statusCode()).isEqualTo(409);
        when(storage.getLimited(eq(key),anyInt())).thenReturn(body);
        var fragment = client.send(get.header("Range","bytes=1-3").build(),bytes);
        assertThat(fragment.statusCode()).isEqualTo(206);
        assertThat(fragment.body()).containsExactly(22,33,44);
    }
}
