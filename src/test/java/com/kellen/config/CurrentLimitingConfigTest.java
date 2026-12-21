package com.kellen.config;

import com.kellen.config.resilience.GatewayErrorHandler;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 限流按登录用户计数（设计稿“限流”）：浏览器会话与 Bearer 令牌都取令牌主体，同一个人算同一个键；没有登录信息时按 IP，取不到地址按
 * {@code ip:unknown}。算出的键放进请求属性，供触发限流时的安全日志取摘要。
 */
class CurrentLimitingConfigTest {

    private static final InetSocketAddress CLIENT = new InetSocketAddress("192.0.2.10", 50000);

    private final KeyResolver resolver = new CurrentLimitingConfig().userKeyResolver();

    @Test
    void sessionAndTokenShareOneKey() {
        ServerWebExchange bearer = signedIn(bearer("kc-user-1"));

        String key = resolve(bearer);

        assertThat(key).isEqualTo("user:kc-user-1");
        assertThat(resolve(signedIn(browserSession("kc-user-1")))).as("浏览器会话与 Bearer 是同一个人").isEqualTo(key);
        assertThat(resolve(signedIn(bearer("kc-user-2")))).isEqualTo("user:kc-user-2");
        assertThat(resolve(signedIn(new AnonymousAuthenticationToken("anonymous", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"))))).isEqualTo("ip:192.0.2.10");
        assertThat(resolve(MockServerWebExchange.from(MockServerHttpRequest.get("/api/x").remoteAddress(CLIENT)))).isEqualTo("ip:192.0.2.10");
        assertThat(resolve(MockServerWebExchange.from(MockServerHttpRequest.get("/api/x")))).isEqualTo("ip:unknown");
        assertThat(bearer.<String>getAttribute(GatewayErrorHandler.RATE_LIMIT_KEY)).as("键留给安全日志取摘要").isEqualTo(key);
    }

    private String resolve(ServerWebExchange exchange) {
        return resolver.resolve(exchange).block(Duration.ofSeconds(5));
    }

    private static ServerWebExchange signedIn(Authentication authentication) {
        return MockServerWebExchange.from(MockServerHttpRequest.get("/api/x").remoteAddress(CLIENT)).mutate()
                .principal(Mono.just(authentication)).build();
    }

    private static Authentication bearer(String subject) {
        return new JwtAuthenticationToken(Jwt.withTokenValue("synthetic-access-token").header("alg", "RS256").subject(subject)
                .claim("user_id", "fixture-user").build());
    }

    private static Authentication browserSession(String subject) {
        OidcIdToken idToken = OidcIdToken.withTokenValue("synthetic-id-token").subject(subject).claim("preferred_username", "fixture-user")
                .build();
        return new OAuth2AuthenticationToken(new DefaultOidcUser(List.of(), idToken), List.of(), "keycloak");
    }
}
