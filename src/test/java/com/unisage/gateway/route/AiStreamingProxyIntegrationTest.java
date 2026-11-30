package com.unisage.gateway.route;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.util.function.Tuple2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The two long-lived /api/v1/ai/** flows the web uses: SSE chat stream and the ingestion WebSocket. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AiStreamingProxyIntegrationTest {

    private static MockWebServer agent;

    @DynamicPropertySource
    static void backendUris(DynamicPropertyRegistry registry) throws IOException {
        agent = new MockWebServer();
        agent.start();
        registry.add("JAVA_BACKEND_URI", () -> RouteTestSupport.baseUrl(agent));
        registry.add("PYTHON_AI_URI", () -> RouteTestSupport.baseUrl(agent));
    }

    @AfterAll
    static void tearDown() throws IOException {
        agent.shutdown();
    }

    @LocalServerPort
    private int localPort;

    @Test
    void chatStream_sseEventsAreForwardedAsTheyArrive_notBufferedUntilTheEnd() {
        // Three equal-size events, the agent writes one per second.
        String event = "data: e1\n\n";
        agent.enqueue(new MockResponse()
                .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
                .setBody(event + event.replace('1', '2') + event.replace('1', '3'))
                .throttleBody(event.length(), 1, TimeUnit.SECONDS));

        List<Tuple2<Long, ServerSentEvent<String>>> received = WebClient.create("http://localhost:" + localPort)
                .post().uri("/api/v1/ai/chat/stream")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .retrieve()
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() { })
                .elapsed()
                .collectList()
                .block(Duration.ofSeconds(15));

        assertThat(received).extracting(t -> t.getT2().data()).containsExactly("e1", "e2", "e3");
        // elapsed() is the gap since the previous element: a buffering proxy would deliver e2/e3
        // right after e1, a streaming one ~1 s apart.
        assertThat(received.get(1).getT1() + received.get(2).getT1()).isGreaterThanOrEqualTo(1_500L);
    }

    @Test
    void ingestionEvents_webSocketUpgrade_isProxied_withIdentityFromTheAccessTokenCookie() throws Exception {
        agent.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                webSocket.send("{\"event\":\"progress\"}");
                webSocket.close(1000, "done");
            }
        }));

        AtomicReference<String> firstFrame = new AtomicReference<>();
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, "accessToken=" + RouteTestSupport.validAccessToken());

        new ReactorNettyWebSocketClient()
                .execute(URI.create("ws://localhost:" + localPort + "/api/v1/ai/ingestion/events"), headers,
                        session -> session.receive().take(1)
                                .doOnNext(message -> firstFrame.set(message.getPayloadAsText()))
                                .then())
                .block(Duration.ofSeconds(10));

        assertThat(firstFrame.get()).isEqualTo("{\"event\":\"progress\"}");
        RecordedRequest handshake = agent.takeRequest(5, TimeUnit.SECONDS);
        assertThat(handshake).isNotNull();
        assertThat(handshake.getPath()).isEqualTo("/api/v1/ingestion/events");
        assertThat(handshake.getHeader("Upgrade")).isEqualToIgnoringCase("websocket");
        assertThat(handshake.getHeader("X-Internal-Secret")).isNotBlank();
        assertThat(handshake.getHeader("X-User-Id")).isEqualTo("user-123");
        assertThat(handshake.getHeader("X-User-Department-Access")).isEqualTo("[]");
    }

    @Test
    void ingestionEvents_webSocketUpgrade_withoutToken_isRejectedBeforeTheAgent() {
        long before = agent.getRequestCount();

        assertThatThrownBy(() -> new ReactorNettyWebSocketClient()
                .execute(URI.create("ws://localhost:" + localPort + "/api/v1/ai/ingestion/events"),
                        session -> session.receive().then())
                .block(Duration.ofSeconds(10)))
                .hasMessageContaining("401");
        assertThat(agent.getRequestCount()).isEqualTo(before);
    }
}
