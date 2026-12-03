package com.kellen.config.security;

import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URI;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR;

/**
 * 网关转发前定下上游应出示的身份（服务身份第二期）：取路由本身 {@code lb://<服务>} 的主机作稳定服务名，期望
 * {@code spiffe://<信任域>/<服务>}，写进 Reactor Context 的 {@link #EXPECTED_PEER}，由 {@link GatewayUpstreamTlsCustomizer} 在请求
 * 发出前核对。灰度只改写 {@code GATEWAY_REQUEST_URL_ATTR}，路由本身不变，所以取到的总是稳定服务名（灰度实例也出示稳定身份），与过滤器先后无关。
 */
@Component
public class GatewayUpstreamIdentityFilter implements GlobalFilter, Ordered {

    /** Reactor Context 里期望的上游身份（{@link SpiffeId}）。 */
    public static final String EXPECTED_PEER = GatewayUpstreamIdentityFilter.class.getName() + ".expectedPeer";

    private final Environment environment;

    public GatewayUpstreamIdentityFilter(Environment environment) {
        this.environment = environment;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (SecurityStartupModes.of("http").orElse(SecurityMode.OFF) == SecurityMode.OFF) {
            return chain.filter(exchange);
        }
        Route route = exchange.getAttribute(GATEWAY_ROUTE_ATTR);
        URI uri = route == null ? null : route.getUri();
        if (uri == null || !"lb".equals(uri.getScheme()) || uri.getHost() == null) {
            // 没有期望时上游核对按不符拒绝（只有 lb:// 路由能转发到服务群）。
            return chain.filter(exchange);
        }
        SpiffeId expected = SpiffeId.forService(environment.getRequiredProperty(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN),
                uri.getHost());
        return chain.filter(exchange).contextWrite(context -> context.put(EXPECTED_PEER, expected));
    }
}
