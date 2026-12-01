package com.unisage.gateway.filter;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestIdFilterTest {

    private static final String VALID_ID = "abc-123_DEF.456";

    private final RequestIdFilter filter = new RequestIdFilter();

    private final Logger accessLogger = (Logger) LoggerFactory.getLogger("com.unisage.gateway.access");
    private final ListAppender<ILoggingEvent> accessLog = new ListAppender<>();
    private Level previousLevel;

    @BeforeEach
    void attachLogCapture() {
        previousLevel = accessLogger.getLevel();
        accessLogger.setLevel(Level.DEBUG);
        accessLog.start();
        accessLogger.addAppender(accessLog);
    }

    @AfterEach
    void detachLogCapture() {
        accessLogger.detachAppender(accessLog);
        accessLogger.setLevel(previousLevel);
        accessLog.stop();
    }

    /** Captures the exchange handed to the rest of the chain, then runs {@code then} on it. */
    private static class CapturingChain implements WebFilterChain {
        final AtomicReference<ServerWebExchange> captured = new AtomicReference<>();
        private final Function<ServerWebExchange, Mono<Void>> then;

        CapturingChain() {
            this(exchange -> Mono.empty());
        }

        CapturingChain(Function<ServerWebExchange, Mono<Void>> then) {
            this.then = then;
        }

        @Override
        public Mono<Void> filter(ServerWebExchange exchange) {
            captured.set(exchange);
            return then.apply(exchange);
        }
    }

    private static String forwardedId(CapturingChain chain) {
        List<String> values = chain.captured.get().getRequest().getHeaders().get("X-Request-ID");
        assertThat(values).hasSize(1);
        return values.get(0);
    }

    private static boolean isUuid(String value) {
        try {
            return UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ---- Incoming header: kept when valid, replaced otherwise ----

    @ParameterizedTest
    @ValueSource(strings = {VALID_ID, "12345678", "550e8400-e29b-41d4-a716-446655440000",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void validIncomingId_isKept_andForwardedDownstream(String incoming) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/master/users/me").header("X-Request-ID", incoming));
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(forwardedId(chain)).isEqualTo(incoming);
        assertThat(exchange.getResponse().getHeaders().get("X-Request-ID")).containsExactly(incoming);
        assertThat(RequestIdFilter.requestId(chain.captured.get())).isEqualTo(incoming);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "short", "has space in it", "evil\r\nINFO forged log line",
            "semi;colon-1234", "slash/1234567", "unicode-éééé",
            // 65 chars: one over the limit
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void invalidIncomingId_isReplacedWithAUuid(String incoming) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/master/users/me").header("X-Request-ID", incoming));
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        String forwarded = forwardedId(chain);
        assertThat(forwarded).isNotEqualTo(incoming);
        assertThat(isUuid(forwarded)).as("UUID: %s", forwarded).isTrue();
        assertThat(exchange.getResponse().getHeaders().get("X-Request-ID")).containsExactly(forwarded);
    }

    @Test
    void missingIncomingId_generatesAUuid_forwardedAndReturned() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/ai/chat/stream"));
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        String forwarded = forwardedId(chain);
        assertThat(isUuid(forwarded)).isTrue();
        assertThat(exchange.getResponse().getHeaders().get("X-Request-ID")).containsExactly(forwarded);
        assertThat(RequestIdFilter.requestId(chain.captured.get())).isEqualTo(forwarded);
        assertThat(chain.captured.get().getLogPrefix()).isEqualTo("[" + forwarded + "] ");
    }

    @Test
    void eachRequestWithoutAnId_getsADifferentOne() {
        CapturingChain first = new CapturingChain();
        CapturingChain second = new CapturingChain();

        filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/x")), first).block();
        filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/x")), second).block();

        assertThat(forwardedId(first)).isNotEqualTo(forwardedId(second));
    }

    @Test
    void duplicatedIncomingHeader_isCollapsedToASingleValue() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/x")
                .header("X-Request-ID", VALID_ID, "second-value-123"));
        CapturingChain chain = new CapturingChain();

        filter.filter(exchange, chain).block();

        assertThat(forwardedId(chain)).isEqualTo(VALID_ID);
    }

    // ---- Response header survives whatever runs after the filter ----

    @Test
    void responseHeader_isReassertedWhenTheResponseCommits() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/v1/master/users/me").header("X-Request-ID", VALID_ID));
        // Simulates a proxied response whose headers (with another X-Request-ID) are copied over ours.
        CapturingChain chain = new CapturingChain(ex -> {
            ex.getResponse().getHeaders().set("X-Request-ID", "downstream-value-999");
            ex.getResponse().setStatusCode(HttpStatus.OK);
            return ex.getResponse().setComplete();
        });

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getHeaders().get("X-Request-ID")).containsExactly(VALID_ID);
    }

    @Test
    void responseHeader_isSetOnAResponseRejectedLaterInTheChain() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/master/users/me"));
        CapturingChain chain = new CapturingChain(ex -> {
            ex.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return ex.getResponse().setComplete();
        });

        filter.filter(exchange, chain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Request-ID")).isEqualTo(forwardedId(chain));
    }

    // ---- Access log ----

    private ILoggingEvent singleAccessLine() {
        assertThat(accessLog.list).hasSize(1);
        return accessLog.list.get(0);
    }

    @Test
    void accessLog_successfulRequest_isInfo_withIdMethodPathWithoutQueryStatusAndDuration() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/master/messages?token=secret-looking&x=1").header("X-Request-ID", VALID_ID));
        CapturingChain chain = new CapturingChain(ex -> {
            ex.getResponse().setStatusCode(HttpStatus.CREATED);
            return ex.getResponse().setComplete();
        });

        filter.filter(exchange, chain).block();

        ILoggingEvent line = singleAccessLine();
        assertThat(line.getLevel()).isEqualTo(Level.INFO);
        assertThat(line.getFormattedMessage())
                .matches("requestId=" + VALID_ID.replace(".", "\\.")
                        + " method=POST path=/api/v1/master/messages status=201 durationMs=\\d+")
                .doesNotContain("token");
    }

    @Test
    void accessLog_5xxResponse_isError() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/ai/x"));
        CapturingChain chain = new CapturingChain(ex -> {
            ex.getResponse().setStatusCode(HttpStatus.BAD_GATEWAY);
            return ex.getResponse().setComplete();
        });

        filter.filter(exchange, chain).block();

        ILoggingEvent line = singleAccessLine();
        assertThat(line.getLevel()).isEqualTo(Level.ERROR);
        assertThat(line.getFormattedMessage()).contains("status=502")
                .startsWith("requestId=" + forwardedId(chain) + " ");
    }

    @Test
    void accessLog_errorWithAStatus_logsThatStatus_andErrorStillPropagates() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/ai/x"));
        CapturingChain chain = new CapturingChain(
                ex -> Mono.error(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)));

        assertThatThrownBy(() -> filter.filter(exchange, chain).block())
                .isInstanceOf(ResponseStatusException.class);

        ILoggingEvent line = singleAccessLine();
        assertThat(line.getLevel()).isEqualTo(Level.ERROR);
        assertThat(line.getFormattedMessage()).contains("status=504");
    }

    @Test
    void accessLog_unexpectedError_logs500() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/ai/x"));
        CapturingChain chain = new CapturingChain(ex -> Mono.error(new IllegalStateException("boom")));

        assertThatThrownBy(() -> filter.filter(exchange, chain).block()).isInstanceOf(IllegalStateException.class);

        ILoggingEvent line = singleAccessLine();
        assertThat(line.getLevel()).isEqualTo(Level.ERROR);
        assertThat(line.getFormattedMessage()).contains("status=500");
    }

    @Test
    void accessLog_clientErrorFromAnException_isInfo() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/nope"));
        CapturingChain chain = new CapturingChain(
                ex -> Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND)));

        assertThatThrownBy(() -> filter.filter(exchange, chain).block());

        ILoggingEvent line = singleAccessLine();
        assertThat(line.getLevel()).isEqualTo(Level.INFO);
        assertThat(line.getFormattedMessage()).contains("path=/nope status=404");
    }

    @Test
    void accessLog_healthProbe_isDebug() {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/actuator/health/liveness"));

        filter.filter(exchange, new CapturingChain()).block();

        assertThat(singleAccessLine().getLevel()).isEqualTo(Level.DEBUG);
    }

    // ---- Ordering ----

    @Test
    void order_runsBeforeEveryOtherFilter() {
        assertThat(filter.getOrder()).isEqualTo(org.springframework.core.Ordered.HIGHEST_PRECEDENCE);
    }
}
