package com.kellen.config.resilience;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * 限流用的 Redis 出错时不放行（设计稿“限流”）：网关自带的限流器在 Redis 出错时放行，并把剩余额度写成 −1；这里认出它，改成
 * {@link RateLimiterUnavailableException}（统一出错处理回 503），带上最里层异常的类名。同步抛出的连接异常同样处理。
 * Redis 正常时的回答不动。
 */
class FailClosedRedisRateLimiterTest {

    private static final String ROUTE = "github-rag";

    /** Nacos {@code logging.yml}（模板在 utils 的 {@code ops/github-dev/nacos/DEFAULT_GROUP}）里设成 {@code OFF} 的日志器。 */
    private static final String LOGGER_SWITCHED_OFF_IN_NACOS = "com.kellen.config.resilience.FailClosedRedisRateLimiter";

    /** 两条守护用例失败时给出的提示：只改上面这个名字不算完，线上关掉的是模板里那一行。 */
    private static final String SYNC_THE_TEMPLATE = "同步改 utils 模板 ops/github-dev/nacos/DEFAULT_GROUP/logging.yml 里设成 OFF 的日志器并重新发布 Nacos，"
            + "否则官方那条带堆栈和 Redis 地址的 ERROR 会回来";

    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);

    private final ReactiveRedisConnectionFactory connections = mock(ReactiveRedisConnectionFactory.class);

    @SuppressWarnings("unchecked")
    private final RedisScript<List<Long>> script = mock(RedisScript.class);

    /** 限流器把模板包一层再交给父类，包的时候要用原模板的连接工厂。 */
    @BeforeEach
    void theTemplateHasAConnectionFactory() {
        doReturn(connections).when(redis).getConnectionFactory();
    }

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

    /**
     * 拒绝时带上最里层异常的类名，回 503 的那行日志靠它说明原因：流里出的错、同步抛出的都记得下来。只带类名，
     * 消息与原因链不带（里面有 Redis 的地址，用文档保留的域名代替）。
     */
    @Test
    void theRefusalNamesTheInnermostCause() {
        assertThat(causeWhen(() -> doReturn(Flux.error(new RedisSystemException("ERR Error running script",
                new IllegalStateException("redis.internal.example:6379"))))
                .when(redis).execute(same(script), anyList(), anyList()))).isEqualTo("IllegalStateException");
        assertThat(causeWhen(() -> doThrow(new RedisConnectionFailureException("Unable to connect to redis.internal.example:6379"))
                .when(redis).execute(same(script), anyList(), anyList()))).isEqualTo("RedisConnectionFailureException");
        assertThat(causeWhen(() -> doReturn(Flux.error(new QueryTimeoutException("Redis command timed out")))
                .when(redis).execute(same(script), anyList(), anyList()))).isEqualTo("QueryTimeoutException");
    }

    /** 每次订阅各记各的：前一次的原因不会留到下一次。第二次让 Redis 直接答出 −1（没有出错），原因就是“未知”。 */
    @Test
    void aCallWithNoRecordedErrorDoesNotInheritAnEarlierCause() {
        FailClosedRedisRateLimiter limiter = limiter(true);
        doReturn(Flux.error(new QueryTimeoutException("Redis command timed out")), Flux.just(List.of(1L, -1L)))
                .when(redis).execute(same(script), anyList(), anyList());
        Mono<RateLimiter.Response> answer = limiter.isAllowed(ROUTE, "user:kc-user-1");

        assertThat(causeOf(answer)).isEqualTo("QueryTimeoutException");
        assertThat(causeOf(answer)).as("同一个 Mono 再订阅一次，是一次新的调用").isEqualTo(RateLimiterUnavailableException.UNKNOWN_CAUSE);
        assertThat(causeOf(limiter.isAllowed(ROUTE, "user:kc-user-2"))).isEqualTo(RateLimiterUnavailableException.UNKNOWN_CAUSE);
    }

    /**
     * 几次调用同时在途，也各记各的：甲先订阅、最后才出错，乙后订阅、先出错，丙没有出错、Redis 直接答出 −1。记录位要是几次调用共用，
     * 丙会带上乙的原因。三次的回答由测试手动放出，不靠时间。
     */
    @Test
    void callsInFlightTogetherKeepTheirOwnCauses() {
        FailClosedRedisRateLimiter limiter = limiter(true);
        Sinks.One<List<Long>> first = Sinks.one();
        Sinks.One<List<Long>> second = Sinks.one();
        Sinks.One<List<Long>> third = Sinks.one();
        doReturn(first.asMono().flux(), second.asMono().flux(), third.asMono().flux())
                .when(redis).execute(same(script), anyList(), anyList());
        CompletableFuture<RateLimiter.Response> a = limiter.isAllowed(ROUTE, "user:kc-user-1").toFuture();
        CompletableFuture<RateLimiter.Response> b = limiter.isAllowed(ROUTE, "user:kc-user-2").toFuture();
        CompletableFuture<RateLimiter.Response> c = limiter.isAllowed(ROUTE, "user:kc-user-3").toFuture();

        second.emitError(new QueryTimeoutException("Redis command timed out"), Sinks.EmitFailureHandler.FAIL_FAST);
        third.emitValue(List.of(1L, -1L), Sinks.EmitFailureHandler.FAIL_FAST);
        first.emitError(new RedisConnectionFailureException("Unable to connect to Redis"), Sinks.EmitFailureHandler.FAIL_FAST);

        assertThat(causeOf(Mono.fromFuture(a))).isEqualTo("RedisConnectionFailureException");
        assertThat(causeOf(Mono.fromFuture(b))).isEqualTo("QueryTimeoutException");
        assertThat(causeOf(Mono.fromFuture(c))).isEqualTo(RateLimiterUnavailableException.UNKNOWN_CAUSE);
    }

    @Test
    void aMissingCauseTypeReadsAsUnknown() {
        assertThat(new RateLimiterUnavailableException().causeType()).isEqualTo("未知");
        assertThat(new RateLimiterUnavailableException(null).causeType()).isEqualTo("未知");
        assertThat(new RateLimiterUnavailableException(" ").causeType()).isEqualTo("未知");
        assertThat(new RateLimiterUnavailableException("QueryTimeoutException").causeType()).isEqualTo("QueryTimeoutException");
    }

    /** 本类改名或换包，要同步改 utils 模板里设成 OFF 的日志器并重新发布，否则官方那条带堆栈和 Redis 地址的 ERROR 会回来。 */
    @Test
    void theClassNameIsTheLoggerSwitchedOffInNacos() {
        assertThat(FailClosedRedisRateLimiter.class.getName()).as("本类改名或换包：" + SYNC_THE_TEMPLATE)
                .isEqualTo(LOGGER_SWITCHED_OFF_IN_NACOS);
    }

    /**
     * 官方限流器在 Redis 出错时自己记一条 ERROR，带堆栈，堆栈里有 Redis 的地址。它的日志器按运行时的类取名，也就是本类的全名，
     * Nacos 的 {@code logging.yml} 就是按这个名字关掉它的。升级网关后它要是换了日志器，这里先红。
     */
    @Test
    void theOfficialLimiterLogsUnderThisClassName() {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        root.addAppender(logged);
        try {
            causeWhen(() -> doReturn(Flux.error(new QueryTimeoutException("Redis command timed out")))
                    .when(redis).execute(same(script), anyList(), anyList()));
        } finally {
            root.detachAppender(logged);
        }

        // 出错的流在订阅它的线程上发出，官方限流器就在这个线程上记日志；别的线程这时记的 ERROR 不算。
        String here = Thread.currentThread().getName();
        List<ILoggingEvent> errors;
        synchronized (logged) {
            errors = logged.list.stream()
                    .filter(event -> event.getLevel() == Level.ERROR && here.equals(event.getThreadName())).toList();
        }
        assertThat(errors).as("官方限流器出错时记的 ERROR").isNotEmpty()
                .allSatisfy(event -> assertThat(event.getLoggerName()).as("官方限流器换了日志器名：" + SYNC_THE_TEMPLATE)
                        .isEqualTo(LOGGER_SWITCHED_OFF_IN_NACOS));
    }

    /** 让 Redis 按 {@code failure} 出错：限流器返回的 Mono 以 {@link RateLimiterUnavailableException} 结束，不同步抛出，也不放行。 */
    private void refuses(boolean includeHeaders, Runnable failure) {
        FailClosedRedisRateLimiter limiter = limiter(includeHeaders);
        failure.run();

        Mono<RateLimiter.Response> answer = limiter.isAllowed(ROUTE, "user:kc-user-1");

        assertThatThrownBy(() -> answer.block(Duration.ofSeconds(5))).isInstanceOf(RateLimiterUnavailableException.class);
    }

    /** 让 Redis 按 {@code failure} 出错，返回这次拒绝带的原因。 */
    private String causeWhen(Runnable failure) {
        FailClosedRedisRateLimiter limiter = limiter(true);
        failure.run();

        return causeOf(limiter.isAllowed(ROUTE, "user:kc-user-1"));
    }

    /** 订阅一次，返回拒绝带的原因；顺带确认异常本身只有固定的消息，不挂原因、不带堆栈。 */
    private static String causeOf(Mono<RateLimiter.Response> answer) {
        Throwable refused = catchThrowable(() -> answer.block(Duration.ofSeconds(5)));

        assertThat(refused).isInstanceOf(RateLimiterUnavailableException.class).hasNoCause().hasMessage("限流用的 Redis 暂时不可用");
        assertThat(refused.getStackTrace()).isEmpty();
        return ((RateLimiterUnavailableException) refused).causeType();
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
