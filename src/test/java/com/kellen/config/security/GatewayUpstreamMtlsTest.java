package com.kellen.config.security;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.traffic.CanaryGrant;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 网关出站 mTLS：转发到各服务时出示网关证书，按路由本身 {@code lb://<服务>} 的稳定服务名核对上游身份（灰度改写到
 * {@code <服务>-canary-<标签>} 的实例出示的也是稳定身份），不符时请求不发出、回 502；浏览器入口（主端口）仍是明文 HTTP。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.name=exposure-isolated", "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false", "management.health.redis.enabled=false",
        "spring.application.name=gateway", "fleet.security.trust-domain=github-dev",
        "fleet.security.http.mode=permissive", "fleet.security.http.server-tls=false",
        "spring.autoconfigure.exclude=com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration",
        "traffic.governance.canary.enabled=true", "spring.cloud.gateway.server.webflux.loadbalancer.use404=true",
        "spring.cloud.loadbalancer.cache.enabled=false", "fleet.resilience.mode=enforce"
})
@ActiveProfiles("exposure-it")
class GatewayUpstreamMtlsTest {

    static final TestPki PKI = TestPki.create("github-dev");

    private static final String SIGNING_KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    private static final TlsUpstream AI = TlsUpstream.start(PKI, "ai");

    private static final TlsUpstream AI_CANARY = TlsUpstream.start(PKI, "ai");

    private static final TlsUpstream WRONG = TlsUpstream.start(PKI, "rag");

    /** 证书由另一个根签发，网关不信任。 */
    private static final TlsUpstream UNTRUSTED = TlsUpstream.start(PKI.otherRoot(), "mcp");

    private static final String BEARER = "Bearer " + FakeKeycloak.get().bearerToken();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @LocalServerPort
    private int port;

    private WebTestClient client;

    @BeforeAll
    static void lockTheHttpStartupModeForThisContext() {
        SecurityStartupModes.resetForTests();
    }

    @DynamicPropertySource
    static void upstreams(DynamicPropertyRegistry registry) {
        FakeKeycloak.register(registry);
        String discovery = "spring.cloud.discovery.client.simple.instances.";
        registry.add(discovery + "ai[0].uri", AI::uri);
        registry.add(discovery + "ai-canary-blue[0].uri", AI_CANARY::uri);
        registry.add(discovery + "report[0].uri", WRONG::uri);
        registry.add(discovery + "mcp[0].uri", UNTRUSTED::uri);
        registry.add("traffic.governance.canary.signing-key", () -> SIGNING_KEY);
        registry.add("traffic.governance.canary.routes.ai.blue", () -> "ai-canary-blue");
        route(registry, 0, "ai", "/api/ai/**", "lb://ai");
        route(registry, 1, "report", "/report/**", "lb://report");
        route(registry, 2, "mcp", "/mcp/**", "lb://mcp");
    }

    private static void route(DynamicPropertyRegistry registry, int index, String id, String path, String uri) {
        String route = "spring.cloud.gateway.server.webflux.routes[" + index + "]";
        registry.add(route + ".id", () -> id);
        registry.add(route + ".uri", () -> uri);
        registry.add(route + ".predicates[0]", () -> "Path=" + path);
    }

    /** 启动模式按 JVM 先记先得：清掉，免得同一测试 JVM 里后面的测试类被带成 permissive。 */
    @AfterAll
    static void stopUpstreams() {
        AI.stop();
        AI_CANARY.stop();
        WRONG.stop();
        UNTRUSTED.stop();
        SecurityStartupModes.resetForTests();
    }

    @BeforeEach
    void setUp() {
        AI.clear();
        AI_CANARY.clear();
        WRONG.clear();
        UNTRUSTED.clear();
        Metrics.globalRegistry.add(registry);
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port)
                .defaultHeader(HttpHeaders.AUTHORIZATION, BEARER).responseTimeout(Duration.ofSeconds(15)).build();
    }

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void httpStartupModeIsPermissiveForThisContext() {
        assertThat(SecurityStartupModes.of("http")).contains(SecurityMode.PERMISSIVE);
    }

    @Test
    void routeToAiReachesAnUpstreamPresentingAi() {
        client.get().uri("/api/ai/x").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("tls:/api/ai/x");

        assertThat(AI.callers()).containsExactly(Optional.of(SpiffeId.forService("github-dev", "gateway")));
    }

    @Test
    void upstreamWithTheWrongIdentityReceivesNoRequest() {
        client.get().uri("/report/x").exchange().expectStatus().isEqualTo(502);

        assertThat(WRONG.requestCount()).isZero();
        Counter mismatches = registry.find("fleet.http.identity.decisions").tags("side", "client", "route", "report",
                "result", "rejected", "reason", "server_mismatch").counter();
        assertThat(mismatches).isNotNull();
        assertThat(mismatches.count()).isEqualTo(1.0);
    }

    /** 身份不符是网关自己拒绝，请求没有发出，不计入熔断：连续 6 次都照样核对、回 502，熔断没有打开。 */
    @Test
    void aWrongIdentityIsNotCounted() {
        for (int i = 0; i < 6; i++) {
            client.get().uri("/report/x").exchange().expectStatus().isEqualTo(502);
        }

        assertThat(WRONG.requestCount()).isZero();
    }

    /** 上游证书不受信任：回 502 JSON，不计入熔断（计划补充 12），连续 6 次都照样握手。 */
    @Test
    void anUntrustedCertificateAnswers502AndIsNotCounted() {
        for (int i = 0; i < 6; i++) {
            client.get().uri("/mcp/x").exchange()
                    .expectStatus().isEqualTo(502)
                    .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                    .expectBody().jsonPath("$.code").isEqualTo("C0001");
        }

        assertThat(UNTRUSTED.requestCount()).isZero();
    }

    @Test
    void canaryRouteExpectsTheStableServiceIdentity() {
        String token = CanaryGrant.issue("ai", "blue", Instant.now().plusSeconds(30), SIGNING_KEY);
        client.get().uri("/api/ai/x").header(CanaryGrant.HEADER, token).exchange().expectStatus().isOk();

        assertThat(AI_CANARY.requestCount()).isEqualTo(1);
        assertThat(AI.requestCount()).isZero();
    }

    @Test
    void browserEntryStaysPlainHttp() throws Exception {
        client.get().uri("/api/ai/x").exchange().expectStatus().isOk();
        try (HttpClient https = HttpClient.newHttpClient()) {
            assertThatThrownBy(() -> https.send(HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/api/ai/x"))
                    .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.discarding()))
                    .isInstanceOf(java.io.IOException.class);
        }
    }

    /** 网关自己的身份来源换成替身（生产由 fleet-identity 的自动配置按私有目录里的证书建立）。 */
    @TestConfiguration(proxyBeanMethods = false)
    static class Identity {

        @Bean
        WorkloadIdentitySource workloadIdentitySource() {
            return new FakeIdentitySource(PKI, "gateway");
        }
    }
}
