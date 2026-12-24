package com.kellen.config.resilience;

import com.kellen.config.security.GatewayErrorResponses;
import com.kellen.resilience.CallRejectedException;
import io.lettuce.core.RedisException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.Response;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.NotFoundException;
import org.springframework.core.Ordered;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.function.Predicate;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_LOADBALANCER_RESPONSE_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/**
 * 网关出错时回什么（设计稿“出错时回什么”），集中在这一处，都用统一的 JSON：
 *
 * <table>
 *     <caption>异常与响应</caption>
 *     <tr><th>情形</th><th>状态码</th><th>业务码</th><th>{@code Retry-After}</th></tr>
 *     <tr><td>超过限流（限流过滤器抛出的 429）</td><td>429</td><td>A0501</td><td>1</td></tr>
 *     <tr><td>限流或会话用的 Redis 不可用</td><td>503</td><td>C0230</td><td>5</td></tr>
 *     <tr><td>熔断打开</td><td>503</td><td>B0220</td><td>打开时长</td></tr>
 *     <tr><td>没有可用实例、连不上</td><td>503</td><td>C0001</td><td>5</td></tr>
 *     <tr><td>转发后连接断开、上游证书不受信任</td><td>502</td><td>C0001</td><td>不带，免得客户端重发写请求</td></tr>
 *     <tr><td>等响应头超时</td><td>504</td><td>B0100</td><td>不带</td></tr>
 * </table>
 *
 * <p>429 和 503 都带 {@code Cache-Control: no-store}。认不得的异常、已经开始写的响应原样往后交，由 Spring Boot 的缺省出错处理接着处理；
 * 灰度没有实例的 503（{@code CanaryRoutingFilter} 自己回）、身份不符的 502 不经这里改写；开了 {@code spring.cloud.loadbalancer.use404}
 * 时没有实例是 404，也原样往后交。</p>
 *
 * <p>出错日志只记异常类名，不记异常消息：连接超时、域名解析失败等异常的消息里带着上游或 Redis 的地址，安全规范不许日志里有内部地址。
 * 目标记选中实例的服务名（如 {@code rag}、{@code rag-canary-blue}），不记地址。</p>
 *
 * <p>Redis 不可用按来源计数（{@value #REDIS_UNAVAILABLE}，{@code source} 为 {@code rate_limiter} 或 {@code session}），计数器启动时
 * 就以 0 登记，告警 {@code FleetGatewayRedisUnavailable} 才有数可比。</p>
 *
 * <p>触发限流写一行 {@code [SECURITY]} 日志：路由、限流键的摘要（SHA-256 前 12 位，同一个人的多次限流能对上，又看不出是谁）、
 * 方法、路径、来源地址和请求号；不记令牌主体与令牌。</p>
 *
 * @author 孙凯伦
 */
@Component
public class GatewayErrorHandler implements WebExceptionHandler, Ordered {

    /** 排在 Spring Boot 的缺省出错处理（−1）之前。 */
    public static final int ORDER = -2;

    /** Redis 不可用而回 503 的次数。 */
    static final String REDIS_UNAVAILABLE = "fleet.gateway.redis.unavailable";

    /** 请求属性：这次请求的限流键（{@code user:<sub>} 或 {@code ip:<地址>}），由限流键解析器放入，日志只记它的摘要。 */
    public static final String RATE_LIMIT_KEY = GatewayErrorHandler.class.getName() + ".rateLimitKey";

    private static final Logger log = LoggerFactory.getLogger(GatewayErrorHandler.class);

    private static final String UNAVAILABLE = "服务暂时不可用，请稍后再试";

    /** 超过限流后多久再试：令牌每秒补充。 */
    private static final Duration AFTER_LIMIT = Duration.ofSeconds(1);

    /** 依赖暂时不可用（Redis、没有实例、连不上）时多久再试。 */
    private static final Duration RETRY_SOON = Duration.ofSeconds(5);

    /** 原因链最多查这么多层，防止自引用或极深的包装。 */
    private static final int MAX_DEPTH = 32;

    /** 限流键摘要的长度（十六进制字符）。 */
    private static final int KEY_DIGEST_LENGTH = 12;

    /** 日志里路径最多记这么长。 */
    private static final int MAX_LOGGED_LENGTH = 256;

    private final Counter rateLimiterRedis;

    private final Counter sessionRedis;

    /**
     * @param meters 指标登记处；没有唯一的一个时用全局登记处
     */
    @Autowired
    public GatewayErrorHandler(ObjectProvider<MeterRegistry> meters) {
        this(meters.getIfUnique(() -> Metrics.globalRegistry));
    }

    GatewayErrorHandler(MeterRegistry meters) {
        this.rateLimiterRedis = redisUnavailable(meters, "rate_limiter");
        this.sessionRedis = redisUnavailable(meters, "session");
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable failure) {
        if (exchange.getResponse().isCommitted()) {
            return Mono.error(failure);
        }
        if (failure instanceof HttpClientErrorException limited && limited.getStatusCode().value() == 429) {
            logLimited(exchange);
            return write(exchange, HttpStatus.TOO_MANY_REQUESTS, "A0501", "请求太频繁，请稍后再试", AFTER_LIMIT);
        }
        if (failure instanceof CallRejectedException rejected && rejected.reason() == CallRejectedException.Reason.BREAKER) {
            // 打开时每个请求都到这里；打开、恢复由 fleet-resilience 记日志，拒绝次数有指标。
            log.debug("熔断打开，直接回 503：目标 {}，泳道 {}，路由 {}", rejected.target(), rejected.lane(), routeId(exchange));
            return write(exchange, HttpStatus.SERVICE_UNAVAILABLE, "B0220", UNAVAILABLE, rejected.retryAfter());
        }
        if (failure instanceof UpstreamCallException upstream) {
            log.warn("转发到上游失败：路由 {}，目标 {}，{}：{}", routeId(exchange), target(exchange), upstream.kind(), rootType(upstream));
            return switch (upstream.kind()) {
                case UNREACHABLE -> write(exchange, HttpStatus.SERVICE_UNAVAILABLE, "C0001", UNAVAILABLE, RETRY_SOON);
                case DISCONNECTED, UNTRUSTED -> write(exchange, HttpStatus.BAD_GATEWAY, "C0001", UNAVAILABLE, null);
                case TIMEOUT -> write(exchange, HttpStatus.GATEWAY_TIMEOUT, "B0100", "处理超时，请稍后再试", null);
            };
        }
        if (failure instanceof NotFoundException missing && missing.getStatusCode().value() == HttpStatus.SERVICE_UNAVAILABLE.value()) {
            log.warn("没有可用实例：路由 {}", routeId(exchange));
            return write(exchange, HttpStatus.SERVICE_UNAVAILABLE, "C0001", UNAVAILABLE, RETRY_SOON);
        }
        if (firstInChain(failure, RateLimiterUnavailableException.class::isInstance) instanceof RateLimiterUnavailableException refused) {
            rateLimiterRedis.increment();
            // 原因是限流器记下的最里层异常的类名：它把 Redis 的异常接住了，这里的原因链上已经没有。
            log.warn("限流用的 Redis 不可用，回 503：路由 {}，{}", routeId(exchange), refused.causeType());
            return write(exchange, HttpStatus.SERVICE_UNAVAILABLE, "C0230", UNAVAILABLE, RETRY_SOON);
        }
        if (firstInChain(failure, t -> t instanceof DataAccessException || t instanceof RedisException) != null) {
            // 网关只有会话存在 Redis（限流器的 Redis 出错由它自己接住，见上一条），其余 Redis 异常都来自读写会话。
            sessionRedis.increment();
            log.warn("会话用的 Redis 不可用，回 503：路由 {}，{}", routeId(exchange), rootType(failure));
            return write(exchange, HttpStatus.SERVICE_UNAVAILABLE, "C0230", UNAVAILABLE, RETRY_SOON);
        }
        return Mono.error(failure);
    }

    private static void logLimited(ServerWebExchange exchange) {
        ServerHttpRequest request = exchange.getRequest();
        InetSocketAddress remote = request.getRemoteAddress();
        log.warn("[SECURITY] 触发限流 route={} key={} method={} path={} remote={} requestId={}", routeId(exchange),
                keyDigest(exchange.getAttribute(RATE_LIMIT_KEY)), request.getMethod(), sanitize(request.getPath().value()),
                remote == null || remote.getAddress() == null ? "-" : remote.getAddress().getHostAddress(), request.getId());
    }

    /** 限流键的 SHA-256 前 {@value #KEY_DIGEST_LENGTH} 位；没有键时是 {@code -}。 */
    private static String keyDigest(String key) {
        if (key == null) {
            return "-";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, KEY_DIGEST_LENGTH);
        } catch (NoSuchAlgorithmException impossible) {
            // 每个 Java 平台都必须提供 SHA-256（MessageDigest 的规范）。
            throw new IllegalStateException(impossible);
        }
    }

    /** 只保留截断后的可见字符，防止路径里的控制字符伪造日志行。 */
    private static String sanitize(String value) {
        if (value == null || value.isEmpty()) {
            return "-";
        }
        StringBuilder result = new StringBuilder(Math.min(value.length(), MAX_LOGGED_LENGTH));
        for (int i = 0; i < value.length() && result.length() < MAX_LOGGED_LENGTH; i++) {
            char c = value.charAt(i);
            result.append(Character.isISOControl(c) ? '_' : c);
        }
        return result.toString();
    }

    private static Mono<Void> write(ServerWebExchange exchange, HttpStatus status, String code, String message, Duration retryAfter) {
        return GatewayErrorResponses.write(exchange, status, code, message, retryAfter);
    }

    private static Counter redisUnavailable(MeterRegistry meters, String source) {
        return Counter.builder(REDIS_UNAVAILABLE)
                .description("网关因 Redis 不可用而回 503 的请求数")
                .tag("source", source)
                .register(meters);
    }

    private static String routeId(ServerWebExchange exchange) {
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        return route == null ? "无" : route.getId();
    }

    /** 选中实例的服务名；没经负载均衡的路由是 {@code 无}。 */
    private static String target(ServerWebExchange exchange) {
        Response<ServiceInstance> selected = exchange.getAttribute(GATEWAY_LOADBALANCER_RESPONSE_ATTR);
        return selected == null || !selected.hasServer() ? "无" : selected.getServer().getServiceId();
    }

    /** 最里层原因的类名，不带消息（见类注释），只记一行，不打堆栈。限流器记原因时也用它。 */
    static String rootType(Throwable failure) {
        Throwable root = failure;
        for (int depth = 0; root.getCause() != null && root.getCause() != root && depth < MAX_DEPTH; depth++) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName();
    }

    /** 原因链上第一个符合 {@code rule} 的异常；没有时是 {@code null}。 */
    private static Throwable firstInChain(Throwable failure, Predicate<Throwable> rule) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (rule.test(current)) {
                return current;
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return null;
    }
}
