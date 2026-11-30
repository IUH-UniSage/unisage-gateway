package com.unisage.gateway.route;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;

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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pins down why production must set CORS_ALLOWED_ORIGINS: left unset, only the localhost dev
 * origins are allowed, and the gateway (seeing http behind Cloudflare) rejects the public origin
 * with 403 before anything reaches a backend - for API calls and for the WebSocket handshake.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DefaultOriginsCorsIntegrationTest {

    private static MockWebServer backend;

    @DynamicPropertySource
    static void backendUris(DynamicPropertyRegistry registry) throws IOException {
        backend = new MockWebServer();
        backend.start();
        registry.add("JAVA_BACKEND_URI", () -> RouteTestSupport.baseUrl(backend));
        registry.add("PYTHON_AI_URI", () -> RouteTestSupport.baseUrl(backend));
    }

    @AfterAll
    static void tearDown() throws IOException {
        backend.shutdown();
    }

    private final WebTestClient webTestClient = WebTestClient.bindToServer().build();

    @LocalServerPort
    private int localPort;

    @Test
    void post_withThePublicOrigin_isRejected_whenCorsAllowedOriginsIsUnset() {
        long before = backend.getRequestCount();

        webTestClient.post()
                .uri(URI.create("http://localhost:" + localPort + "/api/v1/master/auth/login"))
                .header(HttpHeaders.HOST, "unisage.bhub.id.vn")
                .header(HttpHeaders.ORIGIN, PublicOriginCorsIntegrationTest.PUBLIC_ORIGIN)
                .exchange()
                .expectStatus().isForbidden();

        assertThat(backend.getRequestCount()).isEqualTo(before);
    }

    @Test
    void webSocketHandshake_withThePublicOrigin_isRejected_whenCorsAllowedOriginsIsUnset() {
        long before = backend.getRequestCount();
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.ORIGIN, PublicOriginCorsIntegrationTest.PUBLIC_ORIGIN);
        headers.add(HttpHeaders.COOKIE, "accessToken=" + RouteTestSupport.validAccessToken());

        assertThatThrownBy(() -> new ReactorNettyWebSocketClient()
                .execute(URI.create("ws://localhost:" + localPort + "/api/v1/ai/ingestion/events"), headers,
                        session -> session.receive().then())
                .block(Duration.ofSeconds(10)))
                .hasMessageContaining("403");
        assertThat(backend.getRequestCount()).isEqualTo(before);
    }

    @Test
    void post_withADevOrigin_isStillAllowed() {
        backend.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200).setBody("{}"));

        webTestClient.post()
                .uri(URI.create("http://localhost:" + localPort + "/api/v1/master/auth/login"))
                .header(HttpHeaders.ORIGIN, "http://localhost:5173")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:5173");
    }
}
