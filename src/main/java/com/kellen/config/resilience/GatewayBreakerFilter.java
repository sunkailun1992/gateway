package com.kellen.config.resilience;

import com.kellen.config.security.UpstreamIdentityMismatchException;
import com.kellen.resilience.AttemptPermit;
import com.kellen.resilience.FleetResilience;
import com.kellen.resilience.HttpFailures;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.Response;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.TimeoutException;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.net.ssl.SSLException;
import java.security.cert.CertificateException;
import java.util.Optional;
import java.util.function.Predicate;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_LOADBALANCER_RESPONSE_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/**
 * 按上游服务熔断（设计稿“网关·熔断”）：放在选实例（{@link ReactiveLoadBalancerClientFilter}）之后、转发之前，目标和泳道取自
 * 选中实例的服务名，灰度实例 {@code <服务>-canary-<标签>} 的泳道是标签，其余是 {@code stable}。
 *
 * <ul>
 *     <li>转发收到响应头就算成功，上游回的 5xx 也是成功：那是服务自己的回答，原样交给客户端。</li>
 *     <li>只计连不上、断开和等响应头超时；证书不受信任、身份不符、浏览器取消都不计，取消时归还试探名额。</li>
 *     <li>路由元数据 {@value #LONG_RUNNING} 为 {@code true} 的长接口（上传、对话）不参与统计，也不当试探：一个上传可能占几分钟，
 *     拿它当试探，别的请求会一直被拒。它们只在熔断打开时跟着快速失败。</li>
 *     <li>出错按类别包成 {@link UpstreamCallException}，熔断关着（{@code off}）、没经负载均衡的路由也照样归类，由
 *     {@link GatewayErrorHandler} 统一回 JSON；认不得的异常原样往后交。</li>
 * </ul>
 *
 * <p>没有用网关自带的 {@code CircuitBreaker} 过滤器：它按路由起名，分不开灰度泳道；它排在选实例之前，会把“没有实例”也算成失败。</p>
 *
 * @author 孙凯伦
 */
@Component
public class GatewayBreakerFilter implements GlobalFilter, Ordered {

    /** 选实例（10150）之后、真正转发（{@code NettyRoutingFilter}，最低优先级）之前。 */
    public static final int ORDER = ReactiveLoadBalancerClientFilter.LOAD_BALANCER_CLIENT_FILTER_ORDER + 50;

    /** 路由元数据：长接口，不参与熔断统计，也不当试探。 */
    public static final String LONG_RUNNING = "long-running";

    /** 灰度实例服务名里服务和标签之间的分隔（{@code CanaryRoutingFilter} 按它改写目标服务）。 */
    private static final String CANARY = "-canary-";

    /** 稳定泳道。 */
    private static final String STABLE = "stable";

    /** 原因链最多查这么多层，防止自引用或极深的包装。 */
    private static final int MAX_DEPTH = 32;

    private final FleetResilience resilience;

    /**
     * @param resilience 熔断（fleet-resilience 自动配置，档位与阈值来自 Nacos {@code traffic-governance.yaml}）
     */
    public GatewayBreakerFilter(FleetResilience resilience) {
        this.resilience = resilience;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Response<ServiceInstance> selected = exchange.getAttribute(GATEWAY_LOADBALANCER_RESPONSE_ATTR);
        if (selected == null || !selected.hasServer()) {
            // 直连地址的路由没有选实例这一步，不熔断，出错照样归类。
            return chain.filter(exchange).onErrorMap(failure -> classify(failure).wrap(failure));
        }
        Upstream upstream = Upstream.of(selected.getServer().getServiceId());
        if (longRunning(exchange)) {
            return Mono.defer(() -> {
                resilience.requireNotOpen(upstream.target(), upstream.lane());
                return chain.filter(exchange);
            }).onErrorMap(failure -> classify(failure).wrap(failure));
        }
        return Mono.defer(() -> {
            AttemptPermit permit = resilience.enterAttempt(upstream.target(), upstream.lane());
            return Mono.defer(() -> chain.filter(exchange))
                    .doOnSuccess(ignored -> permit.succeeded())
                    .doOnCancel(permit::ignored)
                    .onErrorMap(failure -> record(permit, failure));
        });
    }

    private static boolean longRunning(ServerWebExchange exchange) {
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        // 元数据写在 YAML 里是布尔值，写在 properties 里是字符串，两种都认。
        return route != null && Boolean.parseBoolean(String.valueOf(route.getMetadata().get(LONG_RUNNING)));
    }

    /** 记一次结果并归类：失败按类别记入熔断，其余（证书、身份、认不得的）只归还名额。 */
    private static Throwable record(AttemptPermit permit, Throwable failure) {
        Outcome outcome = classify(failure);
        outcome.category().ifPresentOrElse(permit::failed, permit::ignored);
        return outcome.wrap(failure);
    }

    /**
     * 归类，先命中的为准，每条都查异常自己和整条原因链。
     *
     * <ol>
     *     <li>身份不符（{@link UpstreamIdentityMismatchException}）：请求没有发出，不计，原样往后交（保持原来的 502）；</li>
     *     <li>等响应头超时（网关自己的 {@link TimeoutException}，外面包着 504）：{@code timeout}；</li>
     *     <li>{@link HttpFailures#category} 认得的：{@code connect} 是连不上，{@code timeout} 是超时，{@code disconnected} 是断开；</li>
     *     <li>其余证书与 TLS 异常：证书不受信任，不计；</li>
     *     <li>其余：不计，原样往后交。</li>
     * </ol>
     */
    static Outcome classify(Throwable failure) {
        if (anyInChain(failure, UpstreamIdentityMismatchException.class::isInstance)) {
            return Outcome.UNKNOWN;
        }
        if (anyInChain(failure, TimeoutException.class::isInstance)) {
            return new Outcome(Optional.of("timeout"), UpstreamCallException.Kind.TIMEOUT);
        }
        Optional<String> category = HttpFailures.category(failure);
        if (category.isPresent()) {
            UpstreamCallException.Kind kind = switch (category.get()) {
                case "connect" -> UpstreamCallException.Kind.UNREACHABLE;
                case "timeout" -> UpstreamCallException.Kind.TIMEOUT;
                default -> UpstreamCallException.Kind.DISCONNECTED;
            };
            return new Outcome(category, kind);
        }
        if (anyInChain(failure, t -> t instanceof CertificateException || t instanceof SSLException)) {
            return new Outcome(Optional.empty(), UpstreamCallException.Kind.UNTRUSTED);
        }
        return Outcome.UNKNOWN;
    }

    private static boolean anyInChain(Throwable failure, Predicate<Throwable> rule) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (rule.test(current)) {
                return true;
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return false;
    }

    /**
     * 熔断的目标与泳道。
     *
     * @param target 服务名
     * @param lane   {@code stable} 或灰度标签
     */
    record Upstream(String target, String lane) {

        /** 从选中实例的服务名拆：{@code <服务>-canary-<标签>} 拆成服务和标签，其余是服务名和 {@code stable}。 */
        static Upstream of(String serviceId) {
            int canary = serviceId.indexOf(CANARY);
            if (canary > 0 && canary + CANARY.length() < serviceId.length()) {
                return new Upstream(serviceId.substring(0, canary), serviceId.substring(canary + CANARY.length()));
            }
            return new Upstream(serviceId, STABLE);
        }
    }

    /**
     * 一次出错的归类结果。
     *
     * @param category 记入熔断的失败类别，空表示不计
     * @param kind     回给客户端的类别，空表示认不得
     */
    record Outcome(Optional<String> category, UpstreamCallException.Kind kind) {

        /** 不计入熔断，也不改写响应。 */
        static final Outcome UNKNOWN = new Outcome(Optional.empty(), null);

        /** 认得的包成 {@link UpstreamCallException}，认不得的原样返回。 */
        Throwable wrap(Throwable failure) {
            return kind == null ? failure : new UpstreamCallException(kind, failure);
        }
    }
}
