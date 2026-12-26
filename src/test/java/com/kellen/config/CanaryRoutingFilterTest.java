package com.kellen.config;

import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryRules;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;

/**
 * 选路过滤器自己的几件事：浏览器会话与没登录的请求怎么算，观测标记记的是不是实际去向。整条链路见 {@link CanaryRoutingIntegrationTest}。
 */
class CanaryRoutingFilterTest {

    private static final String SIGNING_KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    @Test
    void aBrowserSessionIsSelectedByItsLoginName() {
        ServerWebExchange forwarded = forward(rules(0), "lb://report/current", session("kc-alice", "Alice"));

        assertThat(destination(forwarded)).isEqualTo("report-canary-gray");
        assertThat(forwarded.getRequest().getHeaders().get(CanaryGrant.HEADER)).hasSize(1);
    }

    @Test
    void aBrowserSessionIsSplitByItsSubject() {
        assertThat(destination(forward(rules(100), "lb://report/current", session("kc-bob", "bob")))).isEqualTo("report-canary-gray");
        assertThat(destination(forward(rules(0), "lb://report/current", session("kc-bob", "bob")))).isEqualTo("report");
    }

    /** 没登录、或者认证方式里认不出登录用户：比例开到 100 也不走灰度，不会因为空值算出一格来。 */
    @Test
    void aRequestWithoutARecognisedUserIsNeverSelected() {
        for (Principal nobody : new Principal[]{null, new TestingAuthenticationToken("alice", "fixture"), session("kc-bob", " ")}) {
            CanaryRules rules = nobody instanceof OAuth2AuthenticationToken ? rules(0) : rules(100);
            ServerWebExchange forwarded = forward(rules, "lb://report/current", nobody);

            assertThat(destination(forwarded)).isEqualTo("report");
            assertThat(forwarded.getRequest().getHeaders().containsHeader(CanaryGrant.HEADER)).isFalse();
        }
    }

    /** 灰度请求记它实际去的那种实例；普通请求只在目标有灰度版本时记 stable，好与灰度对照。 */
    @Test
    void theRouteModeIsTheActualDestination() {
        Principal alice = session("kc-alice", "alice");
        Principal bob = session("kc-bob", "bob");

        assertThat(mode(forward(rules(0), "lb://report/current", alice))).isEqualTo("canary");
        assertThat(mode(forward(rules(0), "lb://user/current", alice))).isEqualTo("stable");
        assertThat(mode(forward(rules(0), "lb://report/current", bob))).isEqualTo("stable");
        assertThat(mode(forward(rules(0), "lb://user/current", bob))).isNull();
        assertThat(mode(forward(CanaryRules.off("gateway"), "lb://report/current", alice))).isNull();
    }

    private static CanaryRules rules(int percent) {
        return new CanaryRules(true, false, "gateway", "gray", SIGNING_KEY, Set.of("report"), Set.of("alice"), percent);
    }

    /** 会话里的登录用户：Spring Security 的 OIDC 登录，声明来自 ID 令牌。 */
    private static OAuth2AuthenticationToken session(String subject, String loginName) {
        Instant now = Instant.now();
        OidcIdToken idToken = new OidcIdToken("fixture-id-token", now, now.plusSeconds(60),
                Map.of("sub", subject, "preferred_username", loginName));
        return new OAuth2AuthenticationToken(new DefaultOidcUser(List.of(), idToken), List.of(), "keycloak");
    }

    private static ServerWebExchange forward(CanaryRules rules, String target, Principal user) {
        ServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/current"));
        exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR, URI.create(target));
        if (user != null) {
            exchange = exchange.mutate().principal(Mono.just(user)).build();
        }
        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        new CanaryRoutingFilter(new CanaryPolicy(rules), new GatewayTrafficGovernanceProperties()).filter(exchange, next -> {
            forwarded.set(next);
            return Mono.empty();
        }).block();
        assertThat(forwarded.get()).as("请求被转发").isNotNull();
        return forwarded.get();
    }

    private static String destination(ServerWebExchange forwarded) {
        URI target = forwarded.getRequiredAttribute(GATEWAY_REQUEST_URL_ATTR);
        return target.getHost();
    }

    private static String mode(ServerWebExchange forwarded) {
        return forwarded.getAttribute(CanaryRoutingFilter.ROUTE_MODE);
    }
}
