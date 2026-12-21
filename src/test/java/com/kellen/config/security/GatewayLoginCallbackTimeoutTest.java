package com.kellen.config.security;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.util.MultiValueMap;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 登录回调校验 ID 令牌时 Keycloak 的公钥接口卡住（收下请求不回包）：取公钥也在整体限时内（设计稿“取 Keycloak 元数据和公钥，
 * 整体 5 秒”，这里给 2 秒），到点按登录失败跳登录失败页。Spring Security 缺省的 ID 令牌解码器取公钥没有超时，会一直挂着。
 *
 * <p>单独一个上下文：ID 令牌的公钥取到后就缓存，同一上下文里先完成过登录，这里就碰不到卡住的公钥接口；登录注册取到后也缓存，
 * 放进 {@link GatewayKeycloakUnavailableTest} 会让它的“启动时连不上回 503”与用例先后有关。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.name=gateway-login-callback-timeout-isolated", "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false", "management.health.redis.enabled=false",
        "server.address=127.0.0.1",
        "spring.autoconfigure.exclude=org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration",
        "gateway.oauth2.metadata-timeout=2s"})
@ActiveProfiles("exposure-it")
@Import(InMemoryWebSessionConfiguration.class)
class GatewayLoginCallbackTimeoutTest {

    private static final FakeKeycloak KEYCLOAK = FakeKeycloak.get();

    private static final String SESSION = "__Host-SESSION";

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        KEYCLOAK.reset();
        FakeKeycloak.register(registry);
    }

    @AfterAll
    static void restore() {
        KEYCLOAK.reset();
    }

    /** 卡住的那次到点放弃、跳登录失败页，没有被记住：Keycloak 恢复后照常登录。 */
    @Test
    void aStuckJwksFailsTheLoginCallbackWithinTheLimit() {
        KEYCLOAK.reset();
        WebTestClient client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).responseTimeout(Duration.ofSeconds(20)).build();
        Callback stuck = startLogin(client);
        KEYCLOAK.hangJwks();

        long started = System.nanoTime();
        EntityExchangeResult<byte[]> failed = stuck.finish(client);
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        assertThat(failed.getStatus().value()).isEqualTo(302);
        assertThat(failed.getResponseHeaders().getLocation()).hasToString(GatewaySecurityConfig.LOGIN_FAILURE);
        assertThat(took).as("到 2 秒的整体限时才放弃，远短于客户端的 20 秒").isBetween(Duration.ofSeconds(2), Duration.ofSeconds(10));
        KEYCLOAK.reset();
        assertThat(startLogin(client).finish(client).getResponseHeaders().getLocation()).as("恢复后照常登录").hasToString("/");
    }

    /** 走到 Keycloak 登录页为止：拿到登录前的会话和回调要带的 state，并让 Keycloak 在 ID 令牌里回带这次的 nonce。 */
    private static Callback startLogin(WebTestClient client) {
        EntityExchangeResult<byte[]> start = client.get().uri("/oauth2/authorization/keycloak").accept(MediaType.TEXT_HTML).exchange()
                .expectStatus().isFound().expectBody().returnResult();
        ResponseCookie session = start.getResponseCookies().getFirst(SESSION);
        assertThat(session).isNotNull();
        MultiValueMap<String, String> query = UriComponentsBuilder.fromUri(start.getResponseHeaders().getLocation()).build().getQueryParams();
        KEYCLOAK.expectNonce(decode(query.getFirst("nonce")));
        return new Callback(session.getValue(), decode(query.getFirst("state")));
    }

    private static String decode(String value) {
        return value == null ? null : URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    /** Keycloak 登录后带授权码回到网关的那一步。 */
    private record Callback(String session, String state) {

        EntityExchangeResult<byte[]> finish(WebTestClient client) {
            return client.get().uri("/login/oauth2/code/keycloak?code={code}&state={state}", FakeKeycloak.CODE, state)
                    .cookie(SESSION, session).accept(MediaType.TEXT_HTML).exchange().expectBody().returnResult();
        }
    }
}
