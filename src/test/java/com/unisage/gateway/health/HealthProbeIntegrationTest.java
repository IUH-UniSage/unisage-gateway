package com.unisage.gateway.health;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Kubernetes probes must answer without a JWT and must stay UP while backend-java and
 * unisage-agent are down: every upstream URI points at a closed port here.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HealthProbeIntegrationTest {

    @DynamicPropertySource
    static void deadBackends(DynamicPropertyRegistry registry) throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        String deadUri = "http://127.0.0.1:" + closedPort;
        registry.add("JAVA_BACKEND_URI", () -> deadUri);
        registry.add("JAVA_BACKEND_OPS_URI", () -> deadUri);
        registry.add("PYTHON_AI_URI", () -> deadUri);
    }

    private final WebTestClient webTestClient = WebTestClient.bindToServer().build();

    @LocalServerPort
    private int localPort;

    private URI uri(String path) {
        return URI.create("http://localhost:" + localPort + path);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"})
    void probe_withoutToken_isUp_evenWithEveryBackendDown(String path) {
        webTestClient.get().uri(uri(path))
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
    }

    @Test
    void probe_withAnInvalidToken_isStillUp() {
        webTestClient.get().uri(uri("/actuator/health/readiness"))
                .header("Authorization", "Bearer garbage-invalid-token")
                .exchange()
                .expectStatus().isOk();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/env", "/actuator/gateway/routes", "/actuator/info"})
    void onlyHealthIsExposed(String path) {
        webTestClient.get().uri(uri(path))
                .exchange()
                .expectStatus().isNotFound();
    }
}
