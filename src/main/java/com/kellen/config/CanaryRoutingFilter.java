package com.kellen.config;

import com.kellen.observability.fleet.TrafficRouteObservation;
import com.kellen.traffic.CanaryContext;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryRoute;
import com.kellen.traffic.CanaryRules;
import io.opentelemetry.api.trace.Span;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.cloud.gateway.support.NotFoundException;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Locale;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_SCHEME_PREFIX_ATTR;

/**
 * 灰度入口：在负载均衡之前决定这个请求去灰度实例还是正常实例。
 *
 * <p>选人只看规则（Nacos {@code canary.yaml}，见 {@link CanaryPolicy}）与校验过的登录用户：名单里的登录名走灰度，其余按用户编号
 * 落在比例之内的走灰度，没登录的都走正常。客户端自己带来的治理头与凭据在 {@link TrafficGovernanceHeaderFilter} 已经删掉。</p>
 *
 * <p>走灰度的请求总带一张签给目标服务的凭据。目标没有灰度版本时去它的正常实例，凭据照带，再往下一跳还能回到灰度；目标有灰度版本、
 * 却一个灰度实例都找不到时回 503（{@code GatewayErrorHandler} 统一写），不悄悄落到正常实例。</p>
 */
@Component
public class CanaryRoutingFilter implements GlobalFilter, Ordered {

    /** 请求属性：实际去了灰度还是正常实例，{@link GatewayClientTracingFilter} 把它写进转发的 span。 */
    static final String ROUTE_MODE = CanaryRoutingFilter.class.getName() + ".mode";

    private final CanaryPolicy policy;

    private final GatewayTrafficGovernanceProperties properties;

    /**
     * @param policy     灰度规则（{@code traffic-canary} 的自动配置，随 Nacos 推送更新）
     * @param properties 治理头的名字
     */
    public CanaryRoutingFilter(CanaryPolicy policy, GatewayTrafficGovernanceProperties properties) {
        this.policy = policy;
        this.properties = properties;
    }

    @Override
    public int getOrder() {
        return RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER + 1;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        URI target = exchange.getAttribute(GATEWAY_REQUEST_URL_ATTR);
        String service = target == null ? null : target.getHost();
        if (namesACanaryInstance(service)) {
            // 路由直接写了灰度实例的注册名，等于绕过选人：不管谁来都拒绝。
            TrafficRouteObservation.record("gateway", CanaryRules.CANARY_LANE, "rejected");
            exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return exchange.getResponse().setComplete();
        }
        if (service == null || !isLoadBalanced(exchange, target)) {
            return chain.filter(exchange);
        }
        Span ingress = Span.current();
        return exchange.getPrincipal()
                .map(SignedInUser::of)
                .filter(user -> policy.selects(user.loginName(), user.subject()))
                .map(user -> policy.route(service, new CanaryContext.Snapshot(policy.rules().tag())))
                .defaultIfEmpty(policy.route(service, null))
                .flatMap(route -> forward(exchange, chain, target, route, ingress));
    }

    private Mono<Void> forward(ServerWebExchange exchange, GatewayFilterChain chain, URI target, CanaryRoute route, Span ingress) {
        if (route.token() == null) {
            CanaryRules rules = policy.rules();
            if (rules.enabled() && rules.hasCanary(route.service())) {
                exchange.getAttributes().put(ROUTE_MODE, CanaryRules.STABLE_LANE);
            }
            return chain.filter(exchange);
        }
        exchange.getAttributes().put(ROUTE_MODE, route.canary() ? CanaryRules.CANARY_LANE : CanaryRules.STABLE_LANE);
        ServerHttpRequest request = exchange.getRequest().mutate().headers(headers -> {
            TrafficGovernanceHeaderFilter.removeDefaultHeaders(headers, properties.getRequest());
            headers.set(CanaryGrant.HEADER, route.token());
        }).build();
        ServerWebExchange marked = exchange.mutate().request(request).build();
        if (!route.canary()) {
            return chain.filter(marked);
        }
        // 只换主机名，路径与查询串原样照转：查询串里有没编码的 =、[、] 也合法，不能在这里校验或重新编码。
        exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR,
                URI.create(UriComponentsBuilder.fromUri(target).host(route.discoveryName()).build().toUriString()));
        return chain.filter(marked).doOnError(NotFoundException.class, missing ->
                TrafficRouteObservation.record(ingress, "gateway", CanaryRules.CANARY_LANE, "unavailable"));
    }

    private static boolean isLoadBalanced(ServerWebExchange exchange, URI target) {
        return "lb".equals(target.getScheme()) || "lb".equals(exchange.getAttribute(GATEWAY_SCHEME_PREFIX_ATTR));
    }

    /** {@link CanaryRules#discoveryName} 的写法是 {@code <服务>-canary-<标签>}；正常服务名里没有这一段。 */
    private static boolean namesACanaryInstance(String service) {
        return service != null && service.toLowerCase(Locale.ROOT).contains("-canary-");
    }
}
