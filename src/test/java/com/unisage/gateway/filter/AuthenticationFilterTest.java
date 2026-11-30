package com.unisage.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.unisage.gateway.security.JwtValidator;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class AuthenticationFilterTest {

    private static final String SECRET = "Unisage_Enterprise_Assistant_Authentication_Secret_Key";
    private static final SecretKey KEY = Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));

    private AuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        JwtValidator jwtValidator = new JwtValidator();
        ReflectionTestUtils.setField(jwtValidator, "jwtSecret", SECRET);
        ReflectionTestUtils.invokeMethod(jwtValidator, "init");
        filter = new AuthenticationFilter(jwtValidator, new ObjectMapper());
    }

    private String validAccessToken() {
        return Jwts.builder()
                .setSubject("user-123")
                .claim("code", "EMP001")
                .claim("role", "ADMIN")
                .claim("type", "access")
                .claim("department_access", List.of("HR", "IT"))
                .claim("permissions", List.of("READ", "WRITE"))
                .setExpiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(KEY)
                .compact();
    }

    private String expiredAccessToken() {
        return Jwts.builder()
                .setSubject("user-123")
                .claim("type", "access")
                .setExpiration(new Date(System.currentTimeMillis() - 60_000))
                .signWith(KEY)
                .compact();
    }

    /** Captures the exchange the filter forwards downstream, without a real Python/service behind it. */
    private static class CapturingChain implements GatewayFilterChain {
        AtomicReference<ServerWebExchange> captured = new AtomicReference<>();

        @Override
        public Mono<Void> filter(ServerWebExchange exchange) {
            captured.set(exchange);
            return Mono.empty();
        }
    }

    // ---- Optional-auth path: /api/v1/ai/chat/stream ----

    @Test
    void optionalAuthPath_validToken_injectsAllFiveHeadersAndProceeds() {
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/ai/chat/stream")
                .header("Authorization", "Bearer " + validAccessToken())
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        ServerHttpRequest forwarded = chain.captured.get().getRequest();
        assertThat(forwarded).isNotNull();
        assertThat(forwarded.getHeaders().getFirst("Authorization")).isEqualTo("Bearer " + tokenUsed(forwarded));
        assertThat(forwarded.getHeaders().getFirst("X-User-Department-Access")).isEqualTo("[\"HR\",\"IT\"]");
        assertThat(forwarded.getHeaders().getFirst("X-User-Permissions")).isEqualTo("[\"READ\",\"WRITE\"]");
        assertThat(forwarded.getHeaders().getFirst("X-User-Id")).isEqualTo("user-123");
        assertThat(forwarded.getHeaders().getFirst("X-User-Role")).isEqualTo("ADMIN");
        assertThat(forwarded.getHeaders().getFirst("X-User-Code")).isEqualTo("EMP001");
        assertThat(exchange.getResponse().getStatusCode()).isNull();
    }

    private String tokenUsed(ServerHttpRequest forwarded) {
        String auth = forwarded.getHeaders().getFirst("Authorization");
        return auth.substring("Bearer ".length());
    }

    @Test
    void optionalAuthPath_invalidToken_rejectsWith401() {
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/ai/chat/stream")
                .header("Authorization", "Bearer garbage-invalid-token")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED);
        assertThat(chain.captured.get()).isNull();
    }

    @Test
    void optionalAuthPath_expiredToken_rejectsWith401() {
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/ai/chat/stream")
                .header("Authorization", "Bearer " + expiredAccessToken())
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED);
        assertThat(chain.captured.get()).isNull();
    }

    @Test
    void optionalAuthPath_noToken_proceedsWithNoUserHeaders() {
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/ai/chat/stream")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        ServerHttpRequest forwarded = chain.captured.get().getRequest();
        assertThat(forwarded).isNotNull();
        assertThat(forwarded.getHeaders().getFirst("Authorization")).isNull();
        assertThat(forwarded.getHeaders().getFirst("X-User-Department-Access")).isNull();
        assertThat(forwarded.getHeaders().getFirst("X-User-Permissions")).isNull();
        assertThat(forwarded.getHeaders().getFirst("X-User-Id")).isNull();
        assertThat(forwarded.getHeaders().getFirst("X-User-Role")).isNull();
        assertThat(forwarded.getHeaders().getFirst("X-User-Code")).isNull();
    }

    @Test
    void optionalAuthPath_conversationsCreate_noToken_proceedsWithNoUserHeaders() {
        // POST /conversations must stay reachable by guests - backend-java
        // creates it with ownerId=null (see ConversationController.create).
        MockServerHttpRequest request = MockServerHttpRequest
                .post("/api/v1/master/conversations")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    @Test
    void optionalAuthPath_sendMessage_noToken_proceedsWithNoUserHeaders() {
        // POST /messages must stay reachable by guests too - backend-java marks
        // it public and enforces guest-session-cookie-based ownership itself.
        MockServerHttpRequest request = MockServerHttpRequest
                .post("/api/v1/master/messages")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    @Test
    void optionalAuthPath_getMyUsageLimits_noToken_proceedsWithNoUserHeaders() {
        // GET /usage-limits/me must stay reachable by guests - their quota is looked up by the
        // guest_session_id cookie that backend-java resolves itself.
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/master/usage-limits/me")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    @Test
    void optionalAuthPath_getGuestConversations_noToken_proceedsWithNoUserHeaders() {
        // GET /conversations/guest must stay reachable by guests - identity comes
        // exclusively from the guest_session_id cookie, resolved by backend-java
        // itself, never from a token or client-supplied id.
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/master/conversations/guest")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    @Test
    void optionalAuthPath_getMessagesByConversation_noToken_proceedsWithNoUserHeaders() {
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/master/messages/conversation/conv-123")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    @Test
    void optionalAuthPath_getDocumentCitation_noToken_proceedsWithNoUserHeaders() {
        // A guest opening a cited public document - backend-java refuses private ones itself.
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/master/documents/doc-123/citation")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    @Test
    void optionalAuthPath_postCalculationFeedback_noToken_proceedsWithNoUserHeaders() {
        // Guest feedback on a calculation answer - ownership is checked by backend-java.
        MockServerHttpRequest request = MockServerHttpRequest
                .post("/api/v1/master/messages/msg-123/calculation-feedback")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    // ---- Existing public path behavior must be unaffected ----

    @Test
    void publicPath_noToken_proceedsWithoutAuth() {
        MockServerHttpRequest request = MockServerHttpRequest
                .post("/api/v1/master/auth/login")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"})
    void healthProbePaths_noToken_proceedWithoutAuth(String path) {
        MockServerHttpRequest request = MockServerHttpRequest.get(path).build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isNull();
        assertThat(chain.captured.get()).isNotNull();
    }

    // ---- Existing private-path behavior must be unaffected, plus gains the 3 new headers ----

    @Test
    void privatePath_noToken_rejectsWith401() {
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/master/users/me")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED);
        assertThat(chain.captured.get()).isNull();
    }

    @Test
    void privatePath_invalidToken_rejectsWith401() {
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/master/users/me")
                .header("Authorization", "Bearer garbage-invalid-token")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.UNAUTHORIZED);
    }

    @Test
    void privatePath_validToken_injectsAllFiveHeaders() {
        MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/v1/master/users/me")
                .header("Authorization", "Bearer " + validAccessToken())
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        ServerHttpRequest forwarded = chain.captured.get().getRequest();
        assertThat(forwarded.getHeaders().getFirst("X-User-Department-Access")).isEqualTo("[\"HR\",\"IT\"]");
        assertThat(forwarded.getHeaders().getFirst("X-User-Permissions")).isEqualTo("[\"READ\",\"WRITE\"]");
        assertThat(forwarded.getHeaders().getFirst("X-User-Id")).isEqualTo("user-123");
        assertThat(forwarded.getHeaders().getFirst("X-User-Role")).isEqualTo("ADMIN");
        assertThat(forwarded.getHeaders().getFirst("X-User-Code")).isEqualTo("EMP001");
    }

    // ---- Client-supplied identity headers must never reach a downstream service ----

    private static MockServerHttpRequest.BaseBuilder<?> withSpoofedIdentity(
            MockServerHttpRequest.BaseBuilder<?> builder) {
        return builder
                .header("X-User-Id", "attacker")
                .header("X-User-Role", "SUPER_ADMIN")
                .header("X-User-Code", "SA-001")
                .header("X-User-Department-Access", "[{\"department_id\":\"*\",\"access_level\":5}]")
                .header("X-User-Permissions", "[\"CHAT_MODEL_ALL\"]");
    }

    private static void assertNoUserHeaders(ServerHttpRequest forwarded) {
        for (String header : List.of("X-User-Id", "X-User-Role", "X-User-Code",
                "X-User-Department-Access", "X-User-Permissions")) {
            assertThat(forwarded.getHeaders().get(header)).as(header).isNull();
        }
    }

    @Test
    void optionalAuthPath_noToken_dropsSpoofedUserHeaders() {
        MockServerHttpRequest request = withSpoofedIdentity(
                MockServerHttpRequest.post("/api/v1/ai/chat/stream")).build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertNoUserHeaders(chain.captured.get().getRequest());
    }

    @Test
    void publicPath_dropsSpoofedUserHeaders() {
        MockServerHttpRequest request = withSpoofedIdentity(
                MockServerHttpRequest.post("/api/v1/master/auth/login")).build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertNoUserHeaders(chain.captured.get().getRequest());
    }

    @Test
    void validToken_replacesSpoofedUserHeadersWithTheTokensClaims() {
        MockServerHttpRequest request = withSpoofedIdentity(
                MockServerHttpRequest.get("/api/v1/master/users/me")
                        .header("Authorization", "Bearer " + validAccessToken())).build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        ServerHttpRequest forwarded = chain.captured.get().getRequest();
        assertThat(forwarded.getHeaders().get("X-User-Id")).containsExactly("user-123");
        assertThat(forwarded.getHeaders().get("X-User-Role")).containsExactly("ADMIN");
        assertThat(forwarded.getHeaders().get("X-User-Code")).containsExactly("EMP001");
        assertThat(forwarded.getHeaders().get("X-User-Permissions")).containsExactly("[\"READ\",\"WRITE\"]");
        assertThat(forwarded.getHeaders().get("X-User-Department-Access")).containsExactly("[\"HR\",\"IT\"]");
    }
}
