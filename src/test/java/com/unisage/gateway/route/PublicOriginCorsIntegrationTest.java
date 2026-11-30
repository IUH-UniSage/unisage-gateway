package com.unisage.gateway.route;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Production k3s setup: web and API share https://unisage.bhub.id.vn, TLS ends at Cloudflare, so the
 * gateway sees plain http and every browser request carrying that Origin counts as cross-origin.
 * With CORS_ALLOWED_ORIGINS set to the public origin, XHR/fetch and the WebSocket handshake pass.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PublicOriginCorsIntegrationTest {

    static final String PUBLIC_ORIGIN = "https://unisage.bhub.id.vn";

    private static MockWebServer backend;

    @DynamicPropertySource
    static void backendUris(DynamicPropertyRegistry registry) throws IOException {
        backend = new MockWebServer();
        backend.start();
        registry.add("JAVA_BACKEND_URI", () -> RouteTestSupport.baseUrl(backend));
        registry.add("PYTHON_AI_URI", () -> RouteTestSupport.baseUrl(backend));
        registry.add("CORS_ALLOWED_ORIGINS", () -> PUBLIC_ORIGIN);
    }

    @AfterAll
    static void tearDown() throws IOException {
        backend.shutdown();
    }

    private final WebTestClient webTestClient = WebTestClient.bindToServer().build();

    @LocalServerPort
    private int localPort;

    @Test
    void post_withThePublicOrigin_isForwarded_withCredentialedCorsHeaders() {
        backend.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        webTestClient.post()
                .uri(URI.create("http://localhost:" + localPort + "/api/v1/master/auth/login"))
                .header(HttpHeaders.HOST, "unisage.bhub.id.vn")
                .header(HttpHeaders.ORIGIN, PUBLIC_ORIGIN)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, PUBLIC_ORIGIN)
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");
    }

    @Test
    void webSocketHandshake_withThePublicOrigin_isProxied() {
        backend.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                webSocket.send("hello");
                webSocket.close(1000, "done");
            }
        }));
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.ORIGIN, PUBLIC_ORIGIN);
        headers.add(HttpHeaders.COOKIE, "accessToken=" + RouteTestSupport.validAccessToken());
        AtomicReference<String> firstFrame = new AtomicReference<>();

        new ReactorNettyWebSocketClient()
                .execute(URI.create("ws://localhost:" + localPort + "/api/v1/ai/ingestion/events"), headers,
                        session -> session.receive().take(1)
                                .doOnNext(message -> firstFrame.set(message.getPayloadAsText()))
                                .then())
                .block(Duration.ofSeconds(10));

        assertThat(firstFrame.get()).isEqualTo("hello");
    }
}
