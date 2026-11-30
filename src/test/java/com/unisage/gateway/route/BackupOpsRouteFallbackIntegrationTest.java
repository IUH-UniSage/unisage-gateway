package com.unisage.gateway.route;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/** JAVA_BACKEND_OPS_URI unset (docker compose / dev): backup endpoints go to JAVA_BACKEND_URI as before. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BackupOpsRouteFallbackIntegrationTest {

    private static MockWebServer mainBackend;

    @DynamicPropertySource
    static void backendUris(DynamicPropertyRegistry registry) throws IOException {
        mainBackend = new MockWebServer();
        mainBackend.start();
        registry.add("JAVA_BACKEND_URI", () -> RouteTestSupport.baseUrl(mainBackend));
        registry.add("PYTHON_AI_URI", () -> RouteTestSupport.baseUrl(mainBackend));
    }

    @AfterAll
    static void tearDown() throws IOException {
        mainBackend.shutdown();
    }

    private final WebTestClient webTestClient = WebTestClient.bindToServer().build();

    @LocalServerPort
    private int localPort;

    @Autowired
    private RouteLocator routeLocator;

    @Test
    void backupRoute_fallsBackToJavaBackendUri() {
        List<Route> routes = routeLocator.getRoutes().collectList().block();
        Route backupRoute = routes.stream()
                .filter(route -> route.getId().equals("java-backup-ops-route"))
                .findFirst()
                .orElseThrow();

        assertThat(backupRoute.getUri()).isEqualTo(URI.create(RouteTestSupport.baseUrl(mainBackend)));
    }

    @Test
    void backupEndpoint_reachesJavaBackend_exactlyAsBefore() throws InterruptedException {
        mainBackend.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        webTestClient.get()
                .uri(URI.create("http://localhost:" + localPort + "/api/v1/master/admin/backups/runs?page=0"))
                .header("Authorization", "Bearer " + RouteTestSupport.validAccessToken())
                .exchange()
                .expectStatus().isOk();

        RecordedRequest recorded = mainBackend.takeRequest(5, TimeUnit.SECONDS);
        assertThat(recorded).isNotNull();
        assertThat(recorded.getPath()).isEqualTo("/api/v1/admin/backups/runs?page=0");
    }
}
