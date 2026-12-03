package com.kellen.config.security;

import com.kellen.security.http.HttpAccessDecision;
import com.kellen.security.http.HttpAccessReason;
import com.kellen.security.http.HttpIdentityDecisions;
import com.kellen.security.identity.FleetWorkloadIdentityAutoConfiguration;
import com.kellen.security.identity.SecurityMode;
import com.kellen.security.identity.SecurityStartupModes;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.WorkloadIdentitySource;
import com.kellen.security.mtls.FleetTlsContexts;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import reactor.netty.Connection;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientRequest;

import javax.net.ssl.SSLPeerUnverifiedException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Optional;

/**
 * 网关转发到各服务的出站 mTLS（服务身份第二期；计划取舍 7）：HTTP 启动模式不是 off 时，转发用的 HttpClient 装上网关证书（每次握手取
 * 当前证书）与只认本信任域的 {@code SpiffeTrustManager}（不做主机名校验）；每个请求发出前再按 {@link GatewayUpstreamIdentityFilter} 定下的
 * 稳定服务名核对上游身份，不符或不是 TLS 就不发出、回 502，记 {@code fleet.http.identity.decisions{side=client, reason=server_mismatch}}。
 * 浏览器入口（主端口）不受影响。
 */
@Component
public class GatewayUpstreamTlsCustomizer implements HttpClientCustomizer {

    private final ObjectProvider<WorkloadIdentitySource> identity;

    private final Environment environment;

    public GatewayUpstreamTlsCustomizer(ObjectProvider<WorkloadIdentitySource> identity, Environment environment) {
        this.identity = identity;
        this.environment = environment;
    }

    @Override
    public HttpClient customize(HttpClient httpClient) {
        if (SecurityStartupModes.of("http").orElse(SecurityMode.OFF) == SecurityMode.OFF) {
            return httpClient;
        }
        SslContext ssl = FleetTlsContexts.nettyClient(identity.getObject(), FleetTlsContexts.inTrustDomain(
                environment.getRequiredProperty(FleetWorkloadIdentityAutoConfiguration.TRUST_DOMAIN)));
        return httpClient.secure(spec -> spec.sslContext(ssl)).doOnRequest(GatewayUpstreamTlsCustomizer::verifyUpstream);
    }

    /**
     * 请求发出前核对上游身份：没有期望、不是 TLS、读不到对端证书或身份不符都不发出。
     */
    static void verifyUpstream(HttpClientRequest request, Connection connection) {
        SpiffeId expected = request.currentContextView().getOrDefault(GatewayUpstreamIdentityFilter.EXPECTED_PEER, null);
        Optional<SpiffeId> actual = peer(connection);
        if (expected == null || actual.isEmpty() || !actual.get().equals(expected)) {
            String route = expected == null ? "unknown" : expected.serviceName();
            HttpIdentityDecisions.record("client", new HttpAccessDecision(route, HttpAccessReason.SERVER_MISMATCH, actual),
                    "rejected");
            throw new UpstreamIdentityMismatchException("上游身份是 " + actual.map(String::valueOf).orElse("无")
                    + "，期望 " + (expected == null ? "（这条路由不转发到服务群）" : expected));
        }
    }

    private static Optional<SpiffeId> peer(Connection connection) {
        SslHandler ssl = connection.channel().pipeline().get(SslHandler.class);
        if (ssl == null) {
            return Optional.empty();
        }
        try {
            Certificate[] chain = ssl.engine().getSession().getPeerCertificates();
            return chain.length > 0 && chain[0] instanceof X509Certificate leaf ? SpiffeId.fromCertificate(leaf) : Optional.empty();
        } catch (SSLPeerUnverifiedException e) {
            return Optional.empty();
        }
    }
}
