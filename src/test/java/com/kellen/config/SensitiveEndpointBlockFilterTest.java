package com.kellen.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接口文档只在显式打开时对外：没配置与配成 false 一样拦截，与运行 profile 无关。
 */
class SensitiveEndpointBlockFilterTest {

    /** 不带内部 HTTP 策略（HTTP 模式 off 时的形态）。 */
    private static final org.springframework.beans.factory.ObjectProvider<com.kellen.security.http.HttpAccessPolicy> NO_POLICY =
            new org.springframework.beans.factory.support.StaticListableBeanFactory()
                    .getBeanProvider(com.kellen.security.http.HttpAccessPolicy.class);

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = false)
    void apiDocsAreBlockedUnlessExplicitlyEnabled(Boolean configured) {
        Outcome outcome = request("/report/v3/api-docs", configured);
        assertThat(outcome.forwarded()).isFalse();
        assertThat(outcome.status()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void apiDocsAreForwardedOnceExplicitlyEnabled() {
        assertThat(request("/report/v3/api-docs", true).forwarded()).isTrue();
    }

    @Test void encodedCustomManagementBaseCannotBypassPublicBlock() {
        MockEnvironment environment = new MockEnvironment().withProperty("management.endpoints.web.base-path", "/ops");
        SensitiveEndpointBlockFilter filter = new SensitiveEndpointBlockFilter(new GatewayExposureProperties(), environment, NO_POLICY);
        for (String path : new String[]{"/%6fps/prometheus", "/report/ops/prometheus", "/report/%6fps/prometheus"}) {
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(org.springframework.http.HttpMethod.GET, java.net.URI.create(path)));
            AtomicBoolean forwarded = new AtomicBoolean();
            filter.filter(exchange, ignored -> { forwarded.set(true); return Mono.empty(); }).block();
            assertThat(forwarded.get()).as(path).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    private static Outcome request(String path, Boolean apiDocsEnabled) {
        GatewayExposureProperties properties = new GatewayExposureProperties();
        properties.setApiDocsEnabled(apiDocsEnabled);
        SensitiveEndpointBlockFilter filter = new SensitiveEndpointBlockFilter(properties, new MockEnvironment(), NO_POLICY);

        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(org.springframework.http.HttpMethod.GET, java.net.URI.create(path)));
        AtomicBoolean forwarded = new AtomicBoolean();
        filter.filter(exchange, ignored -> {
            forwarded.set(true);
            return Mono.empty();
        }).block();
        return new Outcome(forwarded.get(), exchange.getResponse().getStatusCode());
    }

    private record Outcome(boolean forwarded, HttpStatusCode status) {
    }
}
