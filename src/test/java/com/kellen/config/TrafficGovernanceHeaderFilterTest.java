package com.kellen.config;

import com.kellen.traffic.CanaryGrant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关剥掉入站的事务令牌头（服务身份第三期）与灰度凭据：事务令牌只由服务向令牌服务申请、灰度凭据只由网关与各服务自己签，
 * 客户端带进来的一律不转发，不分大小写、不分路由，也不看流量治理开关；别的头照旧转发。
 */
class TrafficGovernanceHeaderFilterTest {

    private static final List<String> PATHS = List.of("/api/ai/chat", "/api/ai-memory/retrievals", "/actuator/health", "/no-such-route");

    @Test
    void inboundTxnTokenHeaderIsStrippedOnEveryRoute() {
        for (boolean governanceEnabled : new boolean[]{true, false}) {
            for (boolean withCanaryGrant : new boolean[]{false, true}) {
                for (String path : PATHS) {
                    String scenario = path + " governance=" + governanceEnabled + " grant=" + withCanaryGrant;
                    MockServerHttpRequest.BaseBuilder<?> builder = MockServerHttpRequest.post(path)
                            .header("Txn-Token", "synthetic-a")
                            .header("txn-token", "synthetic-b")
                            .header("TXN-TOKEN", "synthetic-c")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer synthetic")
                            .header("X-Tenant-Id", "tenant-fixture")
                            .header("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")
                            .header("X-Other", "kept");
                    if (withCanaryGrant) {
                        builder.header(CanaryGrant.HEADER, "grant-fixture");
                    }
                    HttpHeaders forwarded = forward(builder.build(), governanceEnabled);

                    for (String name : List.of("Txn-Token", "txn-token", "TXN-TOKEN", CanaryGrant.HEADER)) {
                        assertThat(forwarded.containsHeader(name)).as(scenario + " " + name).isFalse();
                    }
                    assertThat(forwarded.get("X-Traffic-Lane")).as(scenario + " 缺省泳道只看治理开关")
                            .isEqualTo(governanceEnabled ? List.of("stable") : null);
                    assertThat(forwarded.get(HttpHeaders.AUTHORIZATION)).as(scenario).containsExactly("Bearer synthetic");
                    assertThat(forwarded.get("X-Tenant-Id")).as(scenario).containsExactly("tenant-fixture");
                    assertThat(forwarded.get("traceparent")).as(scenario)
                            .containsExactly("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01");
                    assertThat(forwarded.get("X-Other")).as(scenario).containsExactly("kept");
                }
            }
        }
    }

    private static HttpHeaders forward(MockServerHttpRequest request, boolean governanceEnabled) {
        GatewayTrafficGovernanceProperties properties = new GatewayTrafficGovernanceProperties();
        properties.setEnabled(governanceEnabled);
        AtomicReference<HttpHeaders> forwarded = new AtomicReference<>();
        new TrafficGovernanceHeaderFilter(properties).filter(MockServerWebExchange.from(request), exchange -> {
            forwarded.set(exchange.getRequest().getHeaders());
            return Mono.empty();
        }).block();
        assertThat(forwarded.get()).as("请求被转发").isNotNull();
        return forwarded.get();
    }
}
