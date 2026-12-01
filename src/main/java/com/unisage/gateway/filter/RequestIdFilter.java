package com.unisage.gateway.filter;

import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * Gives every request one X-Request-ID that follows it to backend-java / unisage-agent and back to
 * the browser, and writes one access log line per request, so a user can quote the ID of a failed
 * request and every service's logs can be grepped for it.
 *
 * <p>A {@link WebFilter}, not a gateway GlobalFilter: global filters only run for requests that
 * matched a route, so a GlobalFilter would miss the 404 for an unknown path, a rejected CORS
 * preflight and the actuator probes. At {@link Ordered#HIGHEST_PRECEDENCE} it runs before routing and
 * therefore before every GlobalFilter ({@link InternalPathBlockFilter}, {@link AuthenticationFilter}),
 * so requests they reject carry the ID too.
 *
 * <p>A client-sent ID is kept only if it matches {@link #VALID_REQUEST_ID}; anything else (including
 * CR/LF or other log-injection payloads) is replaced by a fresh UUID before it is logged or forwarded.
 */
@Component
public class RequestIdFilter implements WebFilter, Ordered {

    public static final String REQUEST_ID_HEADER = "X-Request-ID";

    /** Exchange attribute holding the request ID for the filters and handlers that run after this one. */
    public static final String REQUEST_ID_ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";

    static final Pattern VALID_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{8,64}$");

    /** Status logged when the client went away before any response status was committed (nginx's). */
    private static final int CLIENT_CLOSED_REQUEST = 499;

    private static final Logger accessLog = LoggerFactory.getLogger("com.unisage.gateway.access");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        long startNanos = System.nanoTime();
        ServerHttpRequest request = exchange.getRequest();
        String requestId = resolveRequestId(request.getHeaders().getFirst(REQUEST_ID_HEADER));

        exchange.getAttributes().put(REQUEST_ID_ATTRIBUTE, requestId);
        // Spring's own log lines for this exchange (e.g. the error handler's "500 Server Error for
        // HTTP GET ...") are prefixed with "[<log id>] "; make that the request ID too.
        exchange.getAttributes().put(ServerWebExchange.LOG_ID_ATTRIBUTE, requestId);

        // set(), not add(): an invalid or duplicated client value must never reach the backend.
        ServerHttpRequest forwarded = request.mutate()
                .headers(headers -> headers.set(REQUEST_ID_HEADER, requestId))
                .build();

        ServerHttpResponse response = exchange.getResponse();
        response.getHeaders().set(REQUEST_ID_HEADER, requestId);
        // Re-asserted right before the headers are written: the proxied response's headers are
        // copied over this response, and error handlers may rewrite headers after the filter chain.
        response.beforeCommit(() -> {
            response.getHeaders().set(REQUEST_ID_HEADER, requestId);
            return Mono.empty();
        });

        ServerWebExchange mutated = exchange.mutate().request(forwarded).build();
        Throwable[] failure = new Throwable[1];
        return chain.filter(mutated)
                .doOnError(error -> failure[0] = error)
                .doFinally(signal -> logAccess(mutated, requestId, startNanos, signal, failure[0]));
    }

    /** The request ID of an exchange that went through this filter; "-" if it did not (unit tests). */
    public static String requestId(ServerWebExchange exchange) {
        String requestId = exchange.getAttribute(REQUEST_ID_ATTRIBUTE);
        return requestId != null ? requestId : "-";
    }

    static String resolveRequestId(String incoming) {
        if (incoming != null && VALID_REQUEST_ID.matcher(incoming).matches()) {
            return incoming;
        }
        return UUID.randomUUID().toString();
    }

    private void logAccess(ServerWebExchange exchange, String requestId, long startNanos,
                           SignalType signal, Throwable error) {
        ServerHttpRequest request = exchange.getRequest();
        int status = resolveStatus(exchange.getResponse(), signal, error);
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
        // Raw path: no query string, and percent-encoded bytes (e.g. %0A) stay encoded in the log.
        String path = request.getURI().getRawPath();

        String format = "requestId={} method={} path={} status={} durationMs={}";
        Object[] args = {requestId, request.getMethod().name(), path, status, durationMs};
        if (status >= 500) {
            accessLog.error(format, args);
        } else if (isHealthProbe(path)) {
            // Kubernetes probes hit these every few seconds; keep them out of the INFO log.
            accessLog.debug(format, args);
        } else {
            accessLog.info(format, args);
        }
    }

    /**
     * The status the client gets. On an error the response is still uncommitted here - the
     * WebExceptionHandler that writes the error response runs after the filter chain - so the
     * status is derived from the exception the way Spring Boot's DefaultErrorAttributes does.
     */
    private static int resolveStatus(ServerHttpResponse response, SignalType signal, Throwable error) {
        if (signal == SignalType.ON_ERROR && error != null && !response.isCommitted()) {
            if (error instanceof ResponseStatusException statusException) {
                return statusException.getStatusCode().value();
            }
            return MergedAnnotations.from(error.getClass(), MergedAnnotations.SearchStrategy.TYPE_HIERARCHY)
                    .get(ResponseStatus.class)
                    .getValue("code", HttpStatus.class)
                    .map(HttpStatus::value)
                    .orElse(500);
        }
        if (signal == SignalType.CANCEL && !response.isCommitted()) {
            return CLIENT_CLOSED_REQUEST;
        }
        HttpStatusCode statusCode = response.getStatusCode();
        return statusCode != null ? statusCode.value() : 200;
    }

    private static boolean isHealthProbe(String path) {
        return path != null && (path.equals("/actuator/health") || path.startsWith("/actuator/health/"));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
