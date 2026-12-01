package com.unisage.gateway.filter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.unisage.gateway.security.JwtValidator;
import io.jsonwebtoken.Claims;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;

@Component
public class AuthenticationFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(AuthenticationFilter.class);

    private final JwtValidator jwtValidator;
    private final ObjectMapper objectMapper;
    private final List<PathPattern> publicPathPatterns;
    private final List<PathPattern> optionalAuthPathPatterns;

    private static final String ACCESS_TOKEN_COOKIE_NAME = "accessToken";
    private static final String DEPARTMENT_ACCESS_HEADER = "X-User-Department-Access";
    private static final String PERMISSIONS_HEADER = "X-User-Permissions";
    private static final String USER_ID_HEADER = "X-User-Id";
    private static final String USER_ROLE_HEADER = "X-User-Role";
    private static final String USER_CODE_HEADER = "X-User-Code";
    private static final String EMPTY_JSON_ARRAY = "[]";

    /**
     * Identity headers only this filter may set. Downstream services trust them blindly, so any
     * copy the client sent itself is dropped first - otherwise a request without a token (guest
     * or public path) would forward e.g. a forged X-User-Department-Access untouched.
     */
    private static final List<String> TRUSTED_IDENTITY_HEADERS = List.of(
            USER_ID_HEADER, USER_ROLE_HEADER, USER_CODE_HEADER,
            DEPARTMENT_ACCESS_HEADER, PERMISSIONS_HEADER
    );

    private static final List<String> PUBLIC_PATHS = List.of(
            "/api/v1/master/auth/**",
            "/swagger-ui/**",
            "/v3/api-docs/**",
            "/swagger-resources/**",
            "/webjars/**",
            // Kubernetes probes: /actuator/health plus its liveness/readiness groups ("/**" also
            // matches the bare path). Actuator is served by its own handler mapping, so in practice
            // this global filter never sees these requests; listed so that stays true if they are
            // ever routed through the gateway.
            "/actuator/health/**"
    );

    /**
     * Paths that support BOTH logged-in users and anonymous guests: if a Bearer token is present it
     * is validated exactly like a private path (invalid/expired -> 401), but its absence is not an
     * error — the request proceeds with no X-User-* headers (any the client sent are stripped, see
     * TRUSTED_IDENTITY_HEADERS) and downstream treats it as anonymous.
     */
    private static final List<String> OPTIONAL_AUTH_PATHS = List.of(
            "/api/v1/ai/chat/stream",
            "/api/v1/master/conversations",
            "/api/v1/master/conversations/guest",
            "/api/v1/master/messages",
            "/api/v1/master/messages/conversation/**",
            "/api/v1/master/messages/*/calculation-feedback",
            "/api/v1/master/documents/*/citation",
            "/api/v1/master/documents/public",
            "/api/v1/master/categories/public",
            "/api/v1/master/usage-limits/me"
    );

    public AuthenticationFilter(JwtValidator jwtValidator, ObjectMapper objectMapper) {
        this.jwtValidator = jwtValidator;
        this.objectMapper = objectMapper;
        PathPatternParser parser = new PathPatternParser();
        this.publicPathPatterns = PUBLIC_PATHS.stream()
                .map(parser::parse)
                .toList();
        this.optionalAuthPathPatterns = OPTIONAL_AUTH_PATHS.stream()
                .map(parser::parse)
                .toList();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();

        if (isPreflightRequest(request)) {
            return chain.filter(exchange);
        }

        // Set (and already on the request's X-Request-ID header) by RequestIdFilter, which runs first.
        String requestId = RequestIdFilter.requestId(exchange);

        ServerHttpRequest.Builder requestBuilder = request.mutate()
                .headers(headers -> TRUSTED_IDENTITY_HEADERS.forEach(headers::remove));

        String path = request.getURI().getPath();
        log.debug("Gateway matching path: {} requestId={}", path, requestId);

        if (isPublicPath(path)) {
            return chain.filter(exchange.mutate().request(requestBuilder.build()).build());
        }

        String token = extractToken(request);

        if (isOptionalAuthPath(path) && token == null) {
            return chain.filter(exchange.mutate().request(requestBuilder.build()).build());
        }

        Optional<Claims> claims = token == null ? Optional.empty() : jwtValidator.parseIfValidAccessToken(token);

        if (claims.isEmpty()) {
            log.warn("Invalid token for path: {} requestId={}", path, requestId);
            return onError(exchange, HttpStatus.UNAUTHORIZED, "Unauthenticated");
        }

        requestBuilder.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        requestBuilder.header(DEPARTMENT_ACCESS_HEADER,
                toJsonArray(claims.get().get("department_access", List.class), requestId));
        requestBuilder.header(PERMISSIONS_HEADER, toJsonArray(claims.get().get("permissions", List.class), requestId));
        requestBuilder.header(USER_ID_HEADER, claims.get().getSubject());
        requestBuilder.header(USER_ROLE_HEADER, claims.get().get("role", String.class));
        requestBuilder.header(USER_CODE_HEADER, claims.get().get("code", String.class));

        return chain.filter(exchange.mutate().request(requestBuilder.build()).build());
    }

    private String toJsonArray(List<?> claimValue, String requestId) {
        if (claimValue == null) {
            return EMPTY_JSON_ARRAY;
        }
        try {
            return objectMapper.writeValueAsString(claimValue);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize JWT claim to JSON — falling back to empty array requestId={}", requestId, e);
            return EMPTY_JSON_ARRAY;
        }
    }

    private boolean isPublicPath(String path) {
        PathContainer pathContainer = PathContainer.parsePath(path);
        return publicPathPatterns.stream().anyMatch(pattern -> pattern.matches(pathContainer));
    }

    private boolean isOptionalAuthPath(String path) {
        PathContainer pathContainer = PathContainer.parsePath(path);
        return optionalAuthPathPatterns.stream().anyMatch(pattern -> pattern.matches(pathContainer));
    }

    private boolean isPreflightRequest(ServerHttpRequest request) {
        return org.springframework.http.HttpMethod.OPTIONS.equals(request.getMethod())
                && request.getHeaders().containsKey(HttpHeaders.ORIGIN)
                && request.getHeaders().containsKey(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
    }

    private String extractToken(ServerHttpRequest request) {
        String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring(7);
        }
        HttpCookie cookie = request.getCookies().getFirst(ACCESS_TOKEN_COOKIE_NAME);
        if (cookie != null) {
            return cookie.getValue();
        }
        return null;
    }

    private Mono<Void> onError(ServerWebExchange exchange, HttpStatus status, String err) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().add(HttpHeaders.CONTENT_TYPE, "application/json");

        String body = String.format("{\"code\": %d, \"message\": \"%s\"}", 1001, err);
        byte[] bytes = body.getBytes();

        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

    @Override
    public int getOrder() {
        return -1;
    }
}
