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

/**
 * JAVA_BACKEND_OPS_URI set (the k3s case): admin backup endpoints go to the ops backend
 * (backend-0), every other /api/v1/master/** request still goes to JAVA_BACKEND_URI.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BackupOpsRouteIntegrationTest {

    private static MockWebServer mainBackend;
    private static MockWebServer opsBackend;

    @DynamicPropertySource
    static void backendUris(DynamicPropertyRegistry registry) throws IOException {
        mainBackend = new MockWebServer();
        mainBackend.start();
        opsBackend = new MockWebServer();
        opsBackend.start();
        registry.add("JAVA_BACKEND_URI", () -> RouteTestSupport.baseUrl(mainBackend));
        registry.add("JAVA_BACKEND_OPS_URI", () -> RouteTestSupport.baseUrl(opsBackend));
        registry.add("PYTHON_AI_URI", () -> RouteTestSupport.baseUrl(mainBackend));
    }

    @AfterAll
    static void tearDown() throws IOException {
        mainBackend.shutdown();
        opsBackend.shutdown();
    }

    private final WebTestClient webTestClient = WebTestClient.bindToServer().build();

    @LocalServerPort
    private int localPort;

    @Autowired
    private RouteLocator routeLocator;

    @Test
    void backupRoute_isOrderedBeforeTheGeneralMasterRoute_andTargetsTheOpsBackend() {
        List<Route> routes = routeLocator.getRoutes().collectList().block();
        List<String> ids = routes.stream().map(Route::getId).toList();

        assertThat(ids).containsSubsequence("java-backup-ops-route", "java-master-data-route");
        Route backupRoute = routes.get(ids.indexOf("java-backup-ops-route"));
        assertThat(backupRoute.getUri()).isEqualTo(URI.create(RouteTestSupport.baseUrl(opsBackend)));
    }

    @Test
    void backupEndpoint_reachesOpsBackend_withTheMasterPrefixRewritten() throws InterruptedException {
        opsBackend.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        long mainBefore = mainBackend.getRequestCount();

        webTestClient.get()
                .uri(URI.create("http://localhost:" + localPort + "/api/v1/master/admin/backups/overview"))
                .header("Authorization", "Bearer " + RouteTestSupport.validAccessToken())
                .exchange()
                .expectStatus().isOk();

        RecordedRequest recorded = opsBackend.takeRequest(5, TimeUnit.SECONDS);
        assertThat(recorded).isNotNull();
        assertThat(recorded.getPath()).isEqualTo("/api/v1/admin/backups/overview");
        assertThat(recorded.getHeader("X-User-Id")).isEqualTo("user-123");
        assertThat(mainBackend.getRequestCount()).isEqualTo(mainBefore);
    }

    @Test
    void backupPost_reachesOpsBackend() throws InterruptedException {
        opsBackend.enqueue(new MockResponse().setResponseCode(202).setBody("{}"));

        webTestClient.post()
                .uri(URI.create("http://localhost:" + localPort + "/api/v1/master/admin/backups/restores/postgres"))
                .header("Authorization", "Bearer " + RouteTestSupport.validAccessToken())
                .exchange()
                .expectStatus().isAccepted();

        RecordedRequest recorded = opsBackend.takeRequest(5, TimeUnit.SECONDS);
        assertThat(recorded).isNotNull();
        assertThat(recorded.getMethod()).isEqualTo("POST");
        assertThat(recorded.getPath()).isEqualTo("/api/v1/admin/backups/restores/postgres");
    }

    @Test
    void otherMasterEndpoints_stillReachTheMainBackend() throws InterruptedException {
        mainBackend.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        long opsBefore = opsBackend.getRequestCount();

        webTestClient.get()
                .uri(URI.create("http://localhost:" + localPort + "/api/v1/master/admin/backups-report"))
                .header("Authorization", "Bearer " + RouteTestSupport.validAccessToken())
                .exchange()
                .expectStatus().isOk();

        RecordedRequest recorded = mainBackend.takeRequest(5, TimeUnit.SECONDS);
        assertThat(recorded).isNotNull();
        assertThat(recorded.getPath()).isEqualTo("/api/v1/admin/backups-report");
        assertThat(opsBackend.getRequestCount()).isEqualTo(opsBefore);
    }

    @Test
    void backupEndpoint_withoutToken_isRejectedBeforeReachingAnyBackend() {
        long opsBefore = opsBackend.getRequestCount();

        webTestClient.get()
                .uri(URI.create("http://localhost:" + localPort + "/api/v1/master/admin/backups/overview"))
                .exchange()
                .expectStatus().isUnauthorized();

        assertThat(opsBackend.getRequestCount()).isEqualTo(opsBefore);
    }
}
