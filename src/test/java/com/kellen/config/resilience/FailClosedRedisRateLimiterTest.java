package com.kellen.config.resilience;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * 限流用的 Redis 出错时不放行（设计稿“限流”）：网关自带的限流器在 Redis 出错时放行，并把剩余额度写成 −1；这里认出它，改成
 * {@link RateLimiterUnavailableException}（统一出错处理回 503）。同步抛出的连接异常同样处理。Redis 正常时的回答不动。
 */
class FailClosedRedisRateLimiterTest {

    private static final String ROUTE = "github-rag";

    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final RedisScript<List<Long>> script = mock(RedisScript.class);

    @Test
    void aFailingRedisIsNeverAPass() {
        for (boolean includeHeaders : new boolean[]{true, false}) {
            refuses(includeHeaders, () -> doReturn(Flux.error(new RedisSystemException("ERR Error running script", new IllegalStateException())))
                    .when(redis).execute(same(script), anyList(), anyList()));
            refuses(includeHeaders, () -> doThrow(new RedisConnectionFailureException("Unable to connect to Redis"))
                    .when(redis).execute(same(script), anyList(), anyList()));
            refuses(includeHeaders, () -> doReturn(Flux.error(new QueryTimeoutException("Redis command timed out")))
                    .when(redis).execute(same(script), anyList(), anyList()));
        }
    }

    @Test
    void ordinaryAnswersAreUntouched() {
        FailClosedRedisRateLimiter limiter = limiter(true);

        doReturn(Flux.just(List.of(1L, 19L))).when(redis).execute(same(script), anyList(), anyList());
        RateLimiter.Response allowed = limiter.isAllowed(ROUTE, "user:kc-user-1").block(Duration.ofSeconds(5));
        doReturn(Flux.just(List.of(0L, 0L))).when(redis).execute(same(script), anyList(), anyList());
        RateLimiter.Response limited = limiter.isAllowed(ROUTE, "user:kc-user-1").block(Duration.ofSeconds(5));

        assertThat(allowed).satisfies(isAllowed(true, "19"));
        assertThat(limited).satisfies(isAllowed(false, "0"));
    }

    /** 让 Redis 按 {@code failure} 出错：限流器返回的 Mono 以 {@link RateLimiterUnavailableException} 结束，不同步抛出，也不放行。 */
    private void refuses(boolean includeHeaders, Runnable failure) {
        FailClosedRedisRateLimiter limiter = limiter(includeHeaders);
        failure.run();

        Mono<RateLimiter.Response> answer = limiter.isAllowed(ROUTE, "user:kc-user-1");

        assertThatThrownBy(() -> answer.block(Duration.ofSeconds(5))).isInstanceOf(RateLimiterUnavailableException.class);
    }

    private FailClosedRedisRateLimiter limiter(boolean includeHeaders) {
        FailClosedRedisRateLimiter limiter = new FailClosedRedisRateLimiter(redis, script, null);
        limiter.setIncludeHeaders(includeHeaders);
        limiter.getConfig().put(ROUTE, new RedisRateLimiter.Config().setReplenishRate(10).setBurstCapacity(20).setRequestedTokens(1));
        return limiter;
    }

    private static Consumer<RateLimiter.Response> isAllowed(boolean allowed, String remaining) {
        return response -> {
            assertThat(response.isAllowed()).isEqualTo(allowed);
            assertThat(response.getHeaders()).containsEntry(RedisRateLimiter.REMAINING_HEADER, remaining);
        };
    }
}
