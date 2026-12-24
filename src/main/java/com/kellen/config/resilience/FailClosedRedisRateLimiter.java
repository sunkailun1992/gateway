package com.kellen.config.resilience;

import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.support.ConfigurationService;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Redis 出错时不放行的限流器（设计稿“限流”：Redis 出错或超时回 503）。
 *
 * <p>Spring Cloud Gateway 自带的 {@link RedisRateLimiter} 在 Redis 出错时放行：脚本报错、超时（异步出错）和同步抛出的连接异常，
 * 都按“允许、剩余额度 −1”回答。令牌桶脚本算出的剩余额度不会是负数，所以 −1 只表示 Redis 出错。这里在生成响应头时认出它，
 * 改抛 {@link RateLimiterUnavailableException}，由 {@link GatewayErrorHandler} 回 503 并计数；不管是否带响应头，
 * 父类都会经过这一步。{@link #isAllowed} 外面包一层 {@link Mono#defer}，同步抛出的异常也以出错的 Mono 结束。</p>
 *
 * <p>为什么出错：父类把 Redis 的异常吞掉了，只记一条带堆栈的 ERROR，堆栈里有 Redis 的地址。它的日志器按运行时的类取名，
 * 也就是本类的全名，线上在 Nacos 的 {@code logging.yml} 里按这个名字设成了 {@code OFF}（模板在 utils 的
 * {@code ops/github-dev/nacos/DEFAULT_GROUP}）。本类改名或换包要同步改模板并重新发布，{@code FailClosedRedisRateLimiterTest}
 * 有两条用例钉着这个名字。原因改由这里交出去：交给父类的 Redis 客户端包了一层，执行脚本出错时记下异常，拒绝时把最里层异常的
 * 类名放进 {@link RateLimiterUnavailableException}，只有类名，不带消息。每次调用各记各的，记录位随这次订阅的 Reactor 上下文走。</p>
 *
 * <p>Redis 正常时的回答（放行或限流、剩余额度响应头）不变；限流参数仍按路由取 {@code redis-rate-limiter.*}。</p>
 *
 * @author 孙凯伦
 */
public class FailClosedRedisRateLimiter extends RedisRateLimiter {

    /** 父类在 Redis 出错时写的剩余额度。 */
    private static final long REDIS_FAILED = -1L;

    /** Reactor 上下文里的键：这次调用用来记下 Redis 异常的记录位。 */
    private static final String CAUSE_SLOT = FailClosedRedisRateLimiter.class.getName() + ".cause";

    /**
     * 构造限流器（与网关自动配置的 {@link RedisRateLimiter} 参数相同）。
     *
     * @param redisTemplate        Redis 客户端
     * @param script               令牌桶脚本（{@value RedisRateLimiter#REDIS_SCRIPT_NAME}）
     * @param configurationService 按路由绑定 {@code redis-rate-limiter.*} 参数
     */
    public FailClosedRedisRateLimiter(ReactiveStringRedisTemplate redisTemplate, RedisScript<List<Long>> script,
                                      ConfigurationService configurationService) {
        super(new CauseRecordingTemplate(redisTemplate), script, configurationService);
    }

    @Override
    public Mono<Response> isAllowed(String routeId, String id) {
        return Mono.defer(() -> {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            return Mono.defer(() -> super.isAllowed(routeId, id))
                    .onErrorMap(RateLimiterUnavailableException.class, refused -> new RateLimiterUnavailableException(
                            failure.get() == null ? null : GatewayErrorHandler.rootType(failure.get())))
                    .contextWrite(context -> context.put(CAUSE_SLOT, (Consumer<Throwable>) failure::set));
        });
    }

    @Override
    public Map<String, String> getHeaders(Config config, Long tokensLeft) {
        if (tokensLeft != null && tokensLeft == REDIS_FAILED) {
            throw new RateLimiterUnavailableException();
        }
        return super.getHeaders(config, tokensLeft);
    }

    /**
     * 交给父类的 Redis 客户端：执行脚本照旧交给原来的客户端，只在出错时把异常记进这次调用的记录位。父类只用到执行脚本这一个方法。
     */
    private static final class CauseRecordingTemplate extends ReactiveStringRedisTemplate {

        private final ReactiveStringRedisTemplate delegate;

        CauseRecordingTemplate(ReactiveStringRedisTemplate delegate) {
            super(delegate.getConnectionFactory());
            this.delegate = delegate;
        }

        @Override
        public <T> Flux<T> execute(RedisScript<T> script, List<String> keys, List<?> args) {
            return Flux.deferContextual(context -> {
                Consumer<Throwable> slot = context.getOrDefault(CAUSE_SLOT, ignored -> { });
                // 里面再包一层 defer：原客户端同步抛出的异常也变成流里的错误，才记得下来。
                return Flux.defer(() -> delegate.execute(script, keys, args)).doOnError(slot);
            });
        }
    }
}
