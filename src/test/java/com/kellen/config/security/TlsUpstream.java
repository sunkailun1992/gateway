package com.kellen.config.security;

import com.kellen.security.identity.FakeIdentitySource;
import com.kellen.security.identity.SpiffeId;
import com.kellen.security.identity.TestPki;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 测试用的 TLS 上游：出示 {@code identity} 的证书，要客户端证书但不强制，记下每个请求的路径与客户端证书身份。
 */
final class TlsUpstream {

    private final HttpsServer server;

    private final List<Optional<SpiffeId>> callers = new CopyOnWriteArrayList<>();

    private TlsUpstream(HttpsServer server) {
        this.server = server;
    }

    static TlsUpstream start(TestPki pki, String identity) {
        try {
            FakeIdentitySource source = new FakeIdentitySource(pki, identity);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(new KeyManager[]{source.keyManager()}, new TrustManager[]{source.trustManager()}, null);
            HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(context) {
                @Override
                public void configure(HttpsParameters params) {
                    SSLParameters parameters = context.getDefaultSSLParameters();
                    parameters.setWantClientAuth(true);
                    params.setSSLParameters(parameters);
                }
            });
            TlsUpstream upstream = new TlsUpstream(server);
            server.createContext("/", exchange -> {
                Optional<SpiffeId> caller = Optional.empty();
                try {
                    if (exchange instanceof HttpsExchange https
                            && https.getSSLSession().getPeerCertificates()[0] instanceof X509Certificate leaf) {
                        caller = SpiffeId.fromCertificate(leaf);
                    }
                } catch (javax.net.ssl.SSLPeerUnverifiedException none) {
                    caller = Optional.empty();
                }
                upstream.callers.add(caller);
                byte[] body = ("tls:" + exchange.getRequestURI().getRawPath()).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return upstream;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    String uri() {
        return "https://127.0.0.1:" + server.getAddress().getPort();
    }

    int requestCount() {
        return callers.size();
    }

    List<Optional<SpiffeId>> callers() {
        return List.copyOf(callers);
    }

    void clear() {
        callers.clear();
    }

    void stop() {
        server.stop(0);
    }
}
