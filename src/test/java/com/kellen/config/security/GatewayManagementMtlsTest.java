package com.kellen.config.security;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.TestPki;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.mtls.FleetTlsContexts;
import com.kellen.security.mtls.SpiffeTrustManager;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关的独立管理端口（17100）改 HTTPS（网关证书，要客户端证书但不强制），按管理路由核对调用方：只许 prometheus、dev-tools，strict
 * 下其他身份或没证书回 403，permissive 只记“本该拒绝”；运维令牌 {@code actuatorReq} 照旧。策略开了 {@code anonymous-probes} 时，
 * 没有证书的 GET 存活、就绪探针放行（Kubernetes 的 kubelet 探针不带客户端证书），其余照旧。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.name=observability-isolated", "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false",
        "server.address=127.0.0.1", "management.server.address=127.0.0.1",
        "management.endpoints.web.exposure.include=health,prometheus", "management.health.redis.enabled=false",
        "management.endpoint.health.probes.enabled=true",
        "security.actuator.token=synthetic-actuator-token",
        "spring.application.name=gateway", "fleet.security.trust-domain=github-dev",
        "fleet.security.http.mode=permissive", "fleet.security.http.server-tls=false",
        "fleet.security.http.management-callers[0]=prometheus", "fleet.security.http.management-callers[1]=dev-tools",
        "fleet.security.http.default-callers[0]=gateway",
        "spring.autoconfigure.exclude=com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration"
})
class GatewayManagementMtlsTest {

    static final TestPki PKI = TestPki.create("github-dev");

    private static final int MANAGEMENT_PORT = freePort();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Autowired
    private ConfigurableApplicationContext context;

    /**
     * 管理端口用系统属性给：环境后处理器（按它决定管理端口是否上 TLS）在 {@code @DynamicPropertySource} 的值加入之前运行，
     * 生产里这个端口来自 Nacos 配置导入，后处理器看得到。
     */
    @BeforeAll
    static void lockTheHttpStartupModeAndTheManagementPort() {
        SecurityStartupModes.resetForTests();
        System.setProperty("management.server.port", Integer.toString(MANAGEMENT_PORT));
    }

    /** 启动模式按 JVM 先记先得：清掉，免得同一测试 JVM 里后面的测试类被带成 permissive。 */
    @AfterAll
    static void clearTheManagementPort() {
        System.clearProperty("management.server.port");
        SecurityStartupModes.resetForTests();
    }

    @DynamicPropertySource
    static void keycloak(DynamicPropertyRegistry registry) {
        FakeKeycloak.register(registry);
    }

    @BeforeEach
    void addRegistry() {
        Metrics.globalRegistry.add(registry);
    }

    @AfterEach
    void restorePermissive() {
        push("permissive");
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    void httpStartupModeIsPermissiveForThisContext() {
        assertThat(SecurityStartupModes.of("http")).contains(SecurityMode.PERMISSIVE);
    }

    @Test
    void prometheusWithTokenCanScrape() throws Exception {
        assertThat(status(clientCert("prometheus"), "/actuator/prometheus", "synthetic-actuator-token")).isEqualTo(200);
        assertThat(status(clientCert("prometheus"), "/actuator/prometheus", null)).as("运维令牌照旧").isEqualTo(401);
    }

    @Test
    void strictRejectsOtherCallersOnTheManagementPort() throws Exception {
        push("strict");

        assertThat(status(clientCert("gateway"), "/actuator/prometheus", "synthetic-actuator-token")).isEqualTo(403);
        assertThat(status(noClientCert(), "/actuator/health", null)).isEqualTo(403);
        assertThat(status(clientCert("dev-tools"), "/actuator/health", null)).isEqualTo(200);
    }

    @Test
    void permissiveRecordsWouldReject() throws Exception {
        assertThat(status(noClientCert(), "/actuator/health", null)).isEqualTo(200);

        Counter wouldReject = registry.find("fleet.http.identity.decisions").tags("side", "server", "route", "management",
                "result", "would_reject", "reason", "no_identity").counter();
        assertThat(wouldReject).isNotNull();
        assertThat(wouldReject.count()).isEqualTo(1.0);
    }

    /**
     * 策略开了匿名探针：没有证书时只放行 GET 的存活与就绪两个路径，记 anonymous_probe；别的路径、别的方法、路径多一段都照旧 403。
     */
    @Test
    void strictLetsAnonymousProbesThroughWhenThePolicyTurnsThemOn() throws Exception {
        push("strict", true);

        assertThat(status(noClientCert(), "/actuator/health/liveness", null)).isEqualTo(200);
        assertThat(status(noClientCert(), "/actuator/health/readiness", null)).isEqualTo(200);
        assertThat(decisions("allowed", "anonymous_probe")).isEqualTo(2.0);
        assertThat(status(noClientCert(), "/actuator/health", null)).as("不是探针路径").isEqualTo(403);
        assertThat(status(noClientCert(), "/actuator/health/liveness/", null)).as("路径按原样比对，多一段不算").isEqualTo(403);
        assertThat(status(noClientCert(), "/actuator/prometheus", "synthetic-actuator-token")).isEqualTo(403);
        assertThat(status(noClientCert(), "POST", "/actuator/health/liveness", null)).as("只放行 GET").isEqualTo(403);
        assertThat(decisions("rejected", "no_identity")).isEqualTo(4.0);
        assertThat(decisions("allowed", "anonymous_probe")).isEqualTo(2.0);
    }

    @Test
    void strictRejectsAnonymousProbesByDefault() throws Exception {
        push("strict");

        assertThat(status(noClientCert(), "/actuator/health/liveness", null)).isEqualTo(403);
        assertThat(status(noClientCert(), "/actuator/health/readiness", null)).isEqualTo(403);
        assertThat(status(clientCert("prometheus"), "/actuator/health/liveness", null)).as("探针端点本身开着，拦下的是没有证书").isEqualTo(200);
        assertThat(decisions("allowed", "anonymous_probe")).isZero();
    }

    /** 出示了证书就按调用方身份核对，不因为路径是探针而放宽：不在管理路由名单里的调用方照旧 403。 */
    @Test
    void aCallerWithACertificateIsStillCheckedOnTheProbePaths() throws Exception {
        push("strict", true);

        assertThat(status(clientCert("gateway"), "/actuator/health/liveness", null)).isEqualTo(403);
        assertThat(status(clientCert("prometheus"), "/actuator/health/liveness", null)).isEqualTo(200);
        assertThat(decisions("allowed", "anonymous_probe")).isZero();
        assertThat(decisions("rejected", "caller_not_allowed")).isEqualTo(1.0);
    }

    private void push(String mode) {
        push(mode, false);
    }

    private void push(String mode, boolean anonymousProbes) {
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("pushed-http-mode",
                Map.of("fleet.security.http.mode", mode, "fleet.security.http.anonymous-probes", anonymousProbes)));
        context.publishEvent(new EnvironmentChangeEvent(context,
                Set.of("fleet.security.http.mode", "fleet.security.http.anonymous-probes")));
    }

    private double decisions(String result, String reason) {
        Counter counter = registry.find("fleet.http.identity.decisions").tags("side", "server", "route", "management",
                "result", result, "reason", reason).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static int status(SSLContext tls, String path, String token) throws Exception {
        return status(tls, "GET", path, token);
    }

    private static int status(SSLContext tls, String method, String path, String token) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().sslContext(tls).version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + MANAGEMENT_PORT + path))
                    .timeout(Duration.ofSeconds(10)).method(method, HttpRequest.BodyPublishers.noBody());
            if (token != null) {
                request.header("actuatorReq", token);
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private static SSLContext clientCert(String service) {
        return FleetTlsContexts.jdkClient(new FakeIdentitySource(PKI, service), FleetTlsContexts.inTrustDomain("github-dev"));
    }

    private static SSLContext noClientCert() throws Exception {
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[]{new SpiffeTrustManager(() -> List.of(PKI.root()),
                FleetTlsContexts.inTrustDomain("github-dev"))}, null);
        return tls;
    }

    /** 在回环地址上挑：管理端口只绑回环，在全部网卡上挑到的号，回环上可能已被本机别的程序占着。 */
    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Identity {

        @Bean
        WorkloadIdentitySource workloadIdentitySource() {
            return new FakeIdentitySource(PKI, "gateway");
        }
    }
}
