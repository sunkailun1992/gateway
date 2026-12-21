package com.kellen.config.resilience;

import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.support.ConfigurationService;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Redis 出错时不放行的限流器（设计稿“限流”：Redis 出错或超时回 503）。
 *
 * <p>Spring Cloud Gateway 自带的 {@link RedisRateLimiter} 在 Redis 出错时放行：脚本报错、超时（异步出错）和同步抛出的连接异常，
 * 都按“允许、剩余额度 −1”回答。令牌桶脚本算出的剩余额度不会是负数，所以 −1 只表示 Redis 出错。这里在生成响应头时认出它，
 * 改抛 {@link RateLimiterUnavailableException}，由 {@link GatewayErrorHandler} 回 503 并计数；不管是否带响应头，
 * 父类都会经过这一步。{@link #isAllowed} 外面包一层 {@link Mono#defer}，同步抛出的异常也以出错的 Mono 结束。</p>
 *
 * <p>Redis 正常时的回答（放行或限流、剩余额度响应头）不变；限流参数仍按路由取 {@code redis-rate-limiter.*}。</p>
 *
 * @author 孙凯伦
 */
public class FailClosedRedisRateLimiter extends RedisRateLimiter {

    /** 父类在 Redis 出错时写的剩余额度。 */
    private static final long REDIS_FAILED = -1L;

    /**
     * 构造限流器（与网关自动配置的 {@link RedisRateLimiter} 参数相同）。
     *
     * @param redisTemplate        Redis 客户端
     * @param script               令牌桶脚本（{@value RedisRateLimiter#REDIS_SCRIPT_NAME}）
     * @param configurationService 按路由绑定 {@code redis-rate-limiter.*} 参数
     */
    public FailClosedRedisRateLimiter(ReactiveStringRedisTemplate redisTemplate, RedisScript<List<Long>> script,
                                      ConfigurationService configurationService) {
        super(redisTemplate, script, configurationService);
    }

    @Override
    public Mono<Response> isAllowed(String routeId, String id) {
        return Mono.defer(() -> super.isAllowed(routeId, id));
    }

    @Override
    public Map<String, String> getHeaders(Config config, Long tokensLeft) {
        if (tokensLeft != null && tokensLeft == REDIS_FAILED) {
            throw new RateLimiterUnavailableException();
        }
        return super.getHeaders(config, tokensLeft);
    }
}
