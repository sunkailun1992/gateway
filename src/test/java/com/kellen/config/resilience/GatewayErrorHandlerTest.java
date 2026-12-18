package com.kellen.config.resilience;

import com.kellen.resilience.CallRejectedException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.support.NotFoundException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 网关统一出错响应（设计稿“出错时回什么”）：每种异常对应的状态码、业务码、提示、{@code Retry-After} 与 {@code Cache-Control}；
 * 认不得的异常、已经开始写的响应原样往后交；Redis 不可用按来源计数，计数器启动时就以 0 登记。
 */
class GatewayErrorHandlerTest {

    private static final String UNAVAILABLE = "服务暂时不可用，请稍后再试";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final GatewayErrorHandler handler = new GatewayErrorHandler(meters);

    @Test
    void aLimitedRequestAnswers429() {
        HttpClientErrorException limited = HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests",
                new HttpHeaders(), null, null);

        Reply reply = handle(limited);

        reply.is(HttpStatus.TOO_MANY_REQUESTS, "A0501", "请求太频繁，请稍后再试", "1");
        assertThat(reply.headers.getCacheControl()).isEqualTo("no-store");
    }

    @Test
    void redisFailuresAnswer503AndAreCountedBySource() {
        handle(new RateLimiterUnavailableException()).is(HttpStatus.SERVICE_UNAVAILABLE, "C0230", UNAVAILABLE, "5");
        handle(new QueryTimeoutException("Redis command timed out")).is(HttpStatus.SERVICE_UNAVAILABLE, "C0230", UNAVAILABLE, "5");
        Reply lettuce = handle(new RedisCommandTimeoutException("Command timed out after 1 second(s)"));

        lettuce.is(HttpStatus.SERVICE_UNAVAILABLE, "C0230", UNAVAILABLE, "5");
        assertThat(lettuce.headers.getCacheControl()).isEqualTo("no-store");
        assertThat(redisUnavailable("rate_limiter")).isEqualTo(1.0);
        assertThat(redisUnavailable("session")).isEqualTo(2.0);
    }

    @Test
    void redisCountersStartAtZero() {
        assertThat(redisUnavailable("rate_limiter")).isZero();
        assertThat(redisUnavailable("session")).isZero();
    }

    @Test
    void anOpenBreakerAnswers503WithItsOpenDurationRoundedUp() {
        Reply tenSeconds = handle(new CallRejectedException(CallRejectedException.Reason.BREAKER, "user", "stable",
                Duration.ofSeconds(10)));
        Reply halfASecond = handle(new CallRejectedException(CallRejectedException.Reason.BREAKER, "user", "stable",
                Duration.ofMillis(500)));
        Reply justOverOneSecond = handle(new CallRejectedException(CallRejectedException.Reason.BREAKER, "user", "stable",
                Duration.ofMillis(1001)));

        tenSeconds.is(HttpStatus.SERVICE_UNAVAILABLE, "B0220", UNAVAILABLE, "10");
        assertThat(tenSeconds.headers.getCacheControl()).isEqualTo("no-store");
        halfASecond.is(HttpStatus.SERVICE_UNAVAILABLE, "B0220", UNAVAILABLE, "1");
        justOverOneSecond.is(HttpStatus.SERVICE_UNAVAILABLE, "B0220", UNAVAILABLE, "2");
    }

    @Test
    void noInstanceOrNoConnectionAnswers503() {
        handle(NotFoundException.create(false, "Unable to find instance for user"))
                .is(HttpStatus.SERVICE_UNAVAILABLE, "C0001", UNAVAILABLE, "5");
        handle(new UpstreamCallException(UpstreamCallException.Kind.UNREACHABLE, new ConnectException("Connection refused")))
                .is(HttpStatus.SERVICE_UNAVAILABLE, "C0001", UNAVAILABLE, "5");
    }

    @Test
    void aCutOrUntrustedUpstreamAnswers502WithoutRetryAfter() {
        Reply cut = handle(new UpstreamCallException(UpstreamCallException.Kind.DISCONNECTED, new IOException("closed")));
        Reply untrusted = handle(new UpstreamCallException(UpstreamCallException.Kind.UNTRUSTED,
                new java.security.cert.CertificateException("bad")));

        cut.is(HttpStatus.BAD_GATEWAY, "C0001", UNAVAILABLE, null);
        untrusted.is(HttpStatus.BAD_GATEWAY, "C0001", UNAVAILABLE, null);
        assertThat(cut.headers.getCacheControl()).isNull();
    }

    @Test
    void aTimeoutAnswers504WithoutRetryAfter() {
        Reply reply = handle(new UpstreamCallException(UpstreamCallException.Kind.TIMEOUT,
                new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Response took longer than timeout: PT9S")));

        reply.is(HttpStatus.GATEWAY_TIMEOUT, "B0100", "处理超时，请稍后再试", null);
        assertThat(reply.headers.getCacheControl()).isNull();
    }

    @Test
    void unknownFailuresArePassedOn() {
        ResponseStatusException mismatch = new ResponseStatusException(HttpStatus.BAD_GATEWAY, "上游身份不符");
        IllegalStateException unknown = new IllegalStateException("boom");
        HttpClientErrorException forbidden = HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden",
                new HttpHeaders(), null, null);

        for (Throwable failure : new Throwable[]{mismatch, unknown, forbidden}) {
            MockServerWebExchange exchange = exchange();
            assertThatThrownBy(() -> handler.handle(exchange, failure).block(Duration.ofSeconds(5))).isSameAs(failure);
            assertThat(exchange.getResponse().getStatusCode()).isNull();
        }
    }

    @Test
    void aStartedResponseIsLeftAlone() {
        MockServerWebExchange exchange = exchange();
        exchange.getResponse().setComplete().block(Duration.ofSeconds(5));
        RateLimiterUnavailableException failure = new RateLimiterUnavailableException();

        assertThatThrownBy(() -> handler.handle(exchange, failure).block(Duration.ofSeconds(5))).isSameAs(failure);
        assertThat(redisUnavailable("rate_limiter")).isZero();
    }

    private double redisUnavailable(String source) {
        Counter counter = meters.find("fleet.gateway.redis.unavailable").tag("source", source).counter();
        assertThat(counter).as("计数器 source=%s 已登记", source).isNotNull();
        return counter.count();
    }

    private Reply handle(Throwable failure) {
        MockServerWebExchange exchange = exchange();
        handler.handle(exchange, failure).block(Duration.ofSeconds(5));
        return new Reply(exchange);
    }

    private static MockServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/x"));
    }

    /** 写出来的响应。 */
    private static final class Reply {

        private final HttpStatus status;

        private final HttpHeaders headers;

        private final String body;

        Reply(MockServerWebExchange exchange) {
            this.status = HttpStatus.resolve(exchange.getResponse().getStatusCode().value());
            this.headers = exchange.getResponse().getHeaders();
            this.body = exchange.getResponse().getBodyAsString().switchIfEmpty(Mono.just("")).block(Duration.ofSeconds(5));
        }

        void is(HttpStatus expectedStatus, String code, String message, String retryAfter) {
            assertThat(status).isEqualTo(expectedStatus);
            assertThat(body).isEqualTo("{\"success\":false,\"code\":\"" + code + "\",\"data\":null,\"errorMessage\":\"" + message + "\"}");
            assertThat(headers.getFirst(HttpHeaders.CONTENT_TYPE)).isEqualTo("application/json");
            assertThat(headers.getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo(retryAfter);
        }
    }
}
