package com.unisage.gateway.route;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * X-Request-ID end to end: real filter chain and routing, backend-java replaced by a MockWebServer
 * and unisage-agent pointed at a port nothing listens on (gateway-generated 5xx).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RequestIdIntegrationTest {

    private static final String ORIGIN = "http://localhost:3000";

    private static MockWebServer backend;
    private static String deadBackendUrl;

    @DynamicPropertySource
    static void backendUris(DynamicPropertyRegistry registry) throws IOException {
        backend = new MockWebServer();
        backend.start();
        MockWebServer dead = new MockWebServer();
        dead.start();
        deadBackendUrl = RouteTestSupport.baseUrl(dead);
        dead.shutdown();
        registry.add("JAVA_BACKEND_URI", () -> RouteTestSupport.baseUrl(backend));
        registry.add("PYTHON_AI_URI", () -> deadBackendUrl);
    }

    @AfterAll
    static void tearDown() throws IOException {
        backend.shutdown();
    }

    private final WebTestClient webTestClient = WebTestClient.bindToServer().build();

    @LocalServerPort
    private int localPort;

    private final Logger accessLogger = (Logger) LoggerFactory.getLogger("com.unisage.gateway.access");
    private final ListAppender<ILoggingEvent> accessLog = new ListAppender<>();

    @BeforeEach
    void attachLogCapture() {
        accessLog.start();
        accessLogger.addAppender(accessLog);
    }

    @AfterEach
    void detachLogCapture() {
        accessLogger.detachAppender(accessLog);
        accessLog.stop();
    }

    private URI url(String path) {
        return URI.create("http://localhost:" + localPort + path);
    }

    private static String responseId(EntityExchangeResult<?> result) {
        return result.getResponseHeaders().getFirst("X-Request-ID");
    }

    private static boolean isUuid(String value) {
        try {
            return UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
    }

    /** The access log line is written when the exchange completes, which can be just after the client sees it. */
    private String accessLineFor(String requestId) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            String line = accessLog.list.stream()
                    .filter(event -> event.getFormattedMessage().startsWith("requestId=" + requestId + " "))
                    .map(event -> event.getLevel() + " " + event.getFormattedMessage())
                    .findFirst().orElse(null);
            if (line != null) {
                return line;
            }
            Thread.sleep(100);
        }
        return null;
    }

    @Test
    void validClientId_isForwardedToTheBackend_andReturned() throws InterruptedException {
        backend.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        EntityExchangeResult<byte[]> result = webTestClient.post()
                .uri(url("/api/v1/master/auth/login?next=/home"))
                .header("X-Request-ID", "client-id-0001")
                .exchange()
                .expectStatus().isOk()
                .expectBody().returnResult();

        RecordedRequest recorded = backend.takeRequest(5, TimeUnit.SECONDS);
        assertThat(recorded).isNotNull();
        assertThat(recorded.getHeaders().values("X-Request-ID")).containsExactly("client-id-0001");
        assertThat(responseId(result)).isEqualTo("client-id-0001");
        assertThat(accessLineFor("client-id-0001"))
                .matches("INFO requestId=client-id-0001 method=POST path=/api/v1/master/auth/login status=200 durationMs=\\d+");
    }

    @Test
    void invalidClientId_isReplaced_andTheBackendGetsTheSameIdAsTheBrowser() throws InterruptedException {
        backend.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        EntityExchangeResult<byte[]> result = webTestClient.post()
                .uri(url("/api/v1/master/auth/login"))
                .header("X-Request-ID", "not valid!")
                .exchange()
                .expectStatus().isOk()
                .expectBody().returnResult();

        RecordedRequest recorded = backend.takeRequest(5, TimeUnit.SECONDS);
        assertThat(recorded).isNotNull();
        String id = responseId(result);
        assertThat(isUuid(id)).as("UUID: %s", id).isTrue();
        assertThat(recorded.getHeaders().values("X-Request-ID")).containsExactly(id);
    }

    @Test
    void authenticatedRequest_forwardsTheIdWithTheIdentityHeaders() throws InterruptedException {
        backend.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        EntityExchangeResult<byte[]> result = webTestClient.get()
                .uri(url("/api/v1/master/users/me"))
                .header("Authorization", "Bearer " + RouteTestSupport.validAccessToken())
                .exchange()
                .expectStatus().isOk()
                .expectBody().returnResult();

        RecordedRequest recorded = backend.takeRequest(5, TimeUnit.SECONDS);
        assertThat(recorded).isNotNull();
        assertThat(recorded.getHeader("X-User-Id")).isEqualTo("user-123");
        assertThat(isUuid(responseId(result))).isTrue();
        assertThat(recorded.getHeaders().values("X-Request-ID")).containsExactly(responseId(result));
    }

    @Test
    void backendEchoingAnotherId_isOverriddenByTheGatewaysId() {
        backend.enqueue(new MockResponse().setResponseCode(200).setBody("{}")
                .setHeader("X-Request-ID", "backend-made-this-up"));

        webTestClient.post()
                .uri(url("/api/v1/master/auth/login"))
                .header("X-Request-ID", "client-id-0002")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().values("X-Request-ID", values -> assertThat(values).containsExactly("client-id-0002"));
    }

    @Test
    void gateway401_carriesTheId() throws InterruptedException {
        webTestClient.get()
                .uri(url("/api/v1/master/users/me"))
                .header("X-Request-ID", "client-id-0401")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().valueEquals("X-Request-ID", "client-id-0401");

        assertThat(accessLineFor("client-id-0401")).startsWith("INFO ").contains("status=401");
    }

    @Test
    void internalPathBlocked404_carriesTheId() {
        webTestClient.get()
                .uri(url("/api/v1/master/internal/model-registry/snapshot"))
                .header("X-Request-ID", "client-id-0404")
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().valueEquals("X-Request-ID", "client-id-0404");
    }

    @Test
    void unroutedPath404_carriesAGeneratedId() throws InterruptedException {
        EntityExchangeResult<byte[]> result = webTestClient.get()
                .uri(url("/no/such/route"))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().returnResult();

        String id = responseId(result);
        assertThat(isUuid(id)).as("UUID: %s", id).isTrue();
        assertThat(accessLineFor(id)).startsWith("INFO ").contains("path=/no/such/route status=404");
    }

    @Test
    void gateway5xx_whenTheBackendIsDown_carriesTheId_andIsLoggedAsError() throws InterruptedException {
        EntityExchangeResult<byte[]> result = webTestClient.get()
                .uri(url("/api/v1/ai/chat/stream"))
                .header("X-Request-ID", "client-id-0500")
                .exchange()
                .expectStatus().is5xxServerError()
                .expectBody().returnResult();

        assertThat(responseId(result)).isEqualTo("client-id-0500");
        assertThat(accessLineFor("client-id-0500"))
                .startsWith("ERROR ")
                .contains("status=" + result.getStatus().value());
    }

    @Test
    void crossOriginResponse_exposesTheHeaderToTheFrontend() {
        backend.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        webTestClient.post()
                .uri(url("/api/v1/master/auth/login"))
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, ORIGIN)
                .expectHeader().value(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS,
                        value -> assertThat(value).containsIgnoringCase("X-Request-ID"));
    }

    @Test
    void corsPreflight_carriesTheId() {
        webTestClient.options()
                .uri(url("/api/v1/master/auth/login"))
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header("X-Request-ID", "client-id-pref")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Request-ID", "client-id-pref");
    }
}
