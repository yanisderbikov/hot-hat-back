package ru.hothat.media.usecase;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PrivateYoutubeClipSourceTest {
    @Test
    void searchOnlyWakesHealthEndpointWithoutQueryTokenOrVideo() throws Exception {
        var requests = new ConcurrentLinkedQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + exchange.getRequestHeaders().getFirst("X-Hot-Hat-Clip-Token") + " "
                    + exchange.getRequestBody().readAllBytes().length);
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            PrivateYoutubeClipSource.warm(root + "/clip?query=unused").get(5, TimeUnit.SECONDS);
            PrivateYoutubeClipSource.warm(root + "/different").join();
            PrivateYoutubeClipSource.warm("bad URL").join();
            assertEquals(List.of("GET /health null 0"), List.copyOf(requests));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsNonTrustedPlainHttpAndDoesNotSendAuthToken() {
        assertNull(PrivateYoutubeClipSource.fetch(
                "http://example.com/clip", "test-only-secret", "hAmi3ddwJIg", 0));
    }

    @Test
    void successfullyReceivesRealMp4PayloadThroughAuthorizedLocalTestServer() throws Exception {
        byte[] mp4 = new byte[3000];
        mp4[4]='f';mp4[5]='t';mp4[6]='y';mp4[7]='p';
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
        server.createContext("/clip", exchange -> {
            calls.incrementAndGet();
            assertEquals("test-only-secret", exchange.getRequestHeaders().getFirst("X-Hot-Hat-Clip-Token"));
            assertTrue(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                    .contains("\"videoId\":\"hAmi3ddwJIg\""));
            exchange.getResponseHeaders().set("Content-Type", "video/mp4");
            exchange.sendResponseHeaders(200, mp4.length);
            exchange.getResponseBody().write(mp4);
            exchange.close();
        });
        server.start();
        try {
            assertArrayEquals(mp4, PrivateYoutubeClipSource.fetch(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/clip",
                    "test-only-secret", "hAmi3ddwJIg", 42));
            assertEquals(1,calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void busyOrProviderChallengeDoesNotFallThroughToAnonymousExtraction() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),1);
        var calls = new AtomicInteger();
        server.createContext("/clip", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] json = "{\"code\":\"YOUTUBE_BOT_CONFIRMATION_REQUIRED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(calls.incrementAndGet()==1 ? 503 : 422,json.length);
            exchange.getResponseBody().write(json);
            exchange.close();
        });
        server.start();
        try {
            var url="http://127.0.0.1:"+server.getAddress().getPort()+"/clip";
            for (String code:List.of("YOUTUBE_IMPORT_BUSY","YOUTUBE_BOT_CONFIRMATION_REQUIRED")) {
                var ex=assertThrows(ru.hothat.config.ApiException.class,()->
                    PrivateYoutubeClipSource.fetch(url,"test-only-secret","hAmi3ddwJIg",7.5));
                assertEquals(code,ex.getCode());
            }
            assertEquals(2,calls.get());
        } finally { server.stop(0); }
    }

    @Test
    void neverTreatsHtmlOrUnauthorizedResponsesAsVideo() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),1);
        server.createContext("/clip", exchange -> {
            byte[] bytes = "<html>Access denied</html>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","text/html");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            assertNull(PrivateYoutubeClipSource.fetch(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/clip",
                    "test-only-secret", "hAmi3ddwJIg", 0));
        } finally {server.stop(0);}
    }
}
