package com.kellen.config;

import com.kellen.config.security.FakeKeycloak;
import com.kellen.traffic.CanaryGrant;
import com.kellen.traffic.CanaryPolicy;
import com.kellen.traffic.CanaryRules;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 灰度入口的整条链路：真实网关、令牌校验、负载均衡与两组内嵌后端。谁走灰度只看规则（{@code canary.yaml}）与登录用户，
 * 客户端自己带什么都不算数。report 与 absent 登记了灰度版本，其中 absent 的灰度实例没有起来；user 没有灰度版本。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.name=exposure-isolated", "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false", "management.health.redis.enabled=false",
        "traffic.governance.canary.enabled=true", "traffic.governance.canary.tag=gray",
        "traffic.governance.canary.services=report,absent", "traffic.governance.canary.users=alice"
})
@ActiveProfiles("exposure-it")
class CanaryRoutingIntegrationTest {

    private static final String SIGNING_KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    private static final String PUSHED = "pushed-by-the-test";

    private static final StubBackend STABLE = StubBackend.start();

    private static final StubBackend CANARY = StubBackend.start();

    /** 名单里的人。 */
    private static final String ALICE = bearer("kc-alice", "alice");

    /** 名单外的人。 */
    private static final String BOB = bearer("kc-bob", "bob");

    @LocalServerPort
    private int port;

    @Autowired
    private CanaryPolicy policy;

    @Autowired
    private ConfigurableApplicationContext context;

    private CanaryRules configured;

    @DynamicPropertySource
    static void configureRoutes(DynamicPropertyRegistry registry) {
        FakeKeycloak.register(registry);
        String discovery = "spring.cloud.discovery.client.simple.instances.";
        for (String service : new String[]{"report", "absent", "user"}) {
            registry.add(discovery + service + "[0].uri", STABLE::uri);
        }
        registry.add(discovery + "report-canary-gray[0].uri", CANARY::uri);
        registry.add("traffic.governance.canary.signing-key", () -> SIGNING_KEY);
        registerRoute(registry, 0, "report", "/report/**", "lb://report");
        registerRoute(registry, 1, "absent", "/absent/**", "lb://absent");
        registerRoute(registry, 2, "user", "/user/**", "lb://user");
        registerRoute(registry, 3, "static", "/static/**", STABLE.uri());
        registerRoute(registry, 4, "direct", "/direct/**", "lb://report-canary-gray");
    }

    private static void registerRoute(DynamicPropertyRegistry registry, int index, String id, String path, String uri) {
        String route = "spring.cloud.gateway.server.webflux.routes[" + index + "]";
        registry.add(route + ".id", () -> id);
        registry.add(route + ".uri", () -> uri);
        registry.add(route + ".predicates[0]", () -> "Path=" + path);
        if ("report".equals(id)) {
            registry.add(route + ".filters[0]", () -> "RewritePath=/report/(?<segment>.*), /$\\{segment}");
        }
    }

    @AfterAll
    static void stopBackends() {
        STABLE.stop();
        CANARY.stop();
    }

    @BeforeEach
    void setUp() {
        STABLE.clear();
        CANARY.clear();
        configured = policy.rules();
    }

    @AfterEach
    void restoreTheRules() {
        context.getEnvironment().getPropertySources().remove(PUSHED);
        policy.apply(configured);
    }

    @Test
    void aListedUserReachesTheCanaryInstanceWithAGrantForThatService() {
        Instant before = Instant.now();
        client(ALICE).get().uri(URI.create("http://127.0.0.1:" + port + "/report/a%20b?part=a%2Fb&part=c%2Bd"))
                .header("X-Traffic-Lane", "external-lane")
                .header("X-Canary-Tag", "external-tag")
                .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("stub:/a%20b");

        assertThat(CANARY.receivedRequests()).singleElement().satisfies(request -> {
            assertThat(request.target()).isEqualTo("/a%20b?part=a%2Fb&part=c%2Bd");
            assertThat(request.headers().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo(ALICE);
            assertThat(request.headers().containsHeader("X-Traffic-Lane")).isFalse();
            assertThat(request.headers().containsHeader("X-Release-Version")).isFalse();
            assertThat(request.headers().containsHeader("X-Canary-Tag")).isFalse();
            assertGrant(request, "report", before);
        });
        assertThat(STABLE.receivedRequests()).isEmpty();
    }

    /** 查询串里没有编码的 {@code =} 与 {@code []}（Base64 签名、数组参数）是合法写法：走灰度的人和别人一样能用，内容一字不改。 */
    @Test
    void reservedCharactersLeftUnencodedInTheQueryAreForwardedAsTheyAre() {
        for (String user : new String[]{BOB, ALICE}) {
            client(user).get().uri(URI.create("http://127.0.0.1:" + port + "/report/current?sign=YWJjZA==&ids[]=1&ids[]=2"))
                    .exchange().expectStatus().isOk();
        }

        for (StubBackend backend : new StubBackend[]{STABLE, CANARY}) {
            assertThat(backend.receivedRequests()).singleElement()
                    .satisfies(request -> assertThat(request.target()).isEqualTo("/current?sign=YWJjZA==&ids[]=1&ids[]=2"));
        }
    }

    @Test
    void everyoneElseReachesTheStableInstanceWithoutClientGovernanceHeaders() {
        client(BOB).get().uri("/report/current")
                .header("X-Tenant-Id", "fixture-tenant")
                .header("X-Release-Version", "external-version")
                .header("X-Traffic-Lane", "external-lane")
                .header("X-Canary-Tag", "gray")
                .header("X-Canary-Weight", "100")
                .header("dubbo-tag", "gray")
                .header("dubbo.tag", "gray")
                .header("dubbo.force.tag", "true")
                .exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("stub:/current");

        assertThat(STABLE.receivedRequests()).singleElement().satisfies(request -> {
            assertThat(request.headers().getFirst(HttpHeaders.AUTHORIZATION)).isEqualTo(BOB);
            assertThat(request.headers().getFirst("X-Tenant-Id")).isEqualTo("fixture-tenant");
            assertThat(request.headers().getFirst("X-Release-Version")).isEqualTo("1.0.0");
            assertThat(request.headers().getFirst("X-Traffic-Lane")).isEqualTo("stable");
            assertThat(request.headers().containsHeader("X-Canary-Tag")).isFalse();
            assertThat(request.headers().containsHeader("X-Canary-Weight")).isFalse();
            assertThat(request.headers().containsHeader("dubbo-tag")).isFalse();
            assertThat(request.headers().containsHeader("dubbo.tag")).isFalse();
            assertThat(request.headers().containsHeader("dubbo.force.tag")).isFalse();
            assertThat(request.headers().containsHeader(CanaryGrant.HEADER)).isFalse();
        });
        assertThat(CANARY.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Alice", "ALICE", "  alice "})
    void theLoginNameIgnoresCaseAndSurroundingSpaces(String loginName) {
        client(bearer("kc-alice", loginName)).get().uri("/report/current").exchange().expectStatus().isOk();

        assertThat(CANARY.receivedRequests()).hasSize(1);
        assertThat(STABLE.receivedRequests()).isEmpty();
    }

    /** user 没有灰度版本：请求去它的正常实例，凭据照带，user 再调别的服务时还能回到灰度。 */
    @Test
    void aServiceWithoutACanaryVersionStillReceivesTheGrantOnItsStableInstance() {
        Instant before = Instant.now();
        client(ALICE).get().uri("/user/current").exchange().expectStatus().isOk();

        assertThat(STABLE.receivedRequests()).singleElement().satisfies(request -> {
            assertThat(request.target()).isEqualTo("/user/current");
            assertGrant(request, "user", before);
        });
        assertThat(CANARY.receivedRequests()).isEmpty();
    }

    @Test
    void everyoneElseIsSplitByPercentage() {
        policy.apply(rules(Set.of(), 100));
        client(BOB).get().uri("/report/current").exchange().expectStatus().isOk();
        assertThat(CANARY.receivedRequests()).hasSize(1);

        policy.apply(rules(Set.of(), 0));
        client(BOB).get().uri("/report/current").exchange().expectStatus().isOk();
        assertThat(CANARY.receivedRequests()).hasSize(1);
        assertThat(STABLE.receivedRequests()).hasSize(1);
    }

    /** Nacos 推送把名单清空：不用重启，下一个请求就回到正常实例，也不再带凭据。 */
    @Test
    void clearingTheListTakesEffectOnTheNextRequest() {
        client(ALICE).get().uri("/report/current").exchange().expectStatus().isOk();
        assertThat(CANARY.receivedRequests()).hasSize(1);

        String users = CanaryRules.PREFIX + ".users";
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(PUSHED, Map.of(users, "")));
        context.publishEvent(new EnvironmentChangeEvent(context, Set.of(users)));
        client(ALICE).get().uri("/report/current").exchange().expectStatus().isOk();

        assertThat(CANARY.receivedRequests()).as("清空之后不再有灰度请求").hasSize(1);
        assertThat(STABLE.receivedRequests()).singleElement()
                .satisfies(request -> assertThat(request.headers().containsHeader(CanaryGrant.HEADER)).isFalse());
    }

    /** 凭据只由网关与各服务自己签：客户端拿着真凭据也进不了灰度，带着假凭据也不会把名单里的人挡在外面。 */
    @Test
    void aClientSuppliedGrantNeitherSelectsNorBlocks() {
        String genuine = CanaryGrant.issue("report", "gray", Instant.now().plusSeconds(30), SIGNING_KEY);
        client(BOB).get().uri("/report/current").header(CanaryGrant.HEADER, genuine).exchange().expectStatus().isOk();
        assertThat(CANARY.receivedRequests()).isEmpty();
        assertThat(STABLE.receivedRequests()).singleElement()
                .satisfies(request -> assertThat(request.headers().containsHeader(CanaryGrant.HEADER)).isFalse());

        Instant before = Instant.now();
        client(ALICE).get().uri("/report/current").header(CanaryGrant.HEADER, "forged", genuine).exchange().expectStatus().isOk();
        assertThat(CANARY.receivedRequests()).singleElement().satisfies(request -> assertGrant(request, "report", before));
    }

    /** 路由直接写了灰度实例的注册名：绕过了选人，名单内外的人都拒绝。 */
    @Test
    void aRouteNamingACanaryInstanceIsForbidden() {
        for (String user : new String[]{ALICE, BOB}) {
            client(user).get().uri("/direct/current").exchange().expectStatus().isForbidden();
        }

        assertThat(STABLE.receivedRequests()).isEmpty();
        assertThat(CANARY.receivedRequests()).isEmpty();
    }

    /** 该有灰度实例却一个都没有：照统一出错格式回 503，不悄悄落到正常实例；名单外的人不受影响。 */
    @Test
    void aMissingCanaryInstanceAnswers503InsteadOfFallingBack() {
        client(ALICE).get().uri("/absent/current").exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().valueEquals(HttpHeaders.RETRY_AFTER, "5")
                .expectBody().jsonPath("$.success").isEqualTo(false).jsonPath("$.code").isEqualTo("C0001");
        assertThat(STABLE.receivedRequests()).isEmpty();

        client(BOB).get().uri("/absent/current").exchange().expectStatus().isOk();
        assertThat(STABLE.receivedRequests()).hasSize(1);
        assertThat(CANARY.receivedRequests()).isEmpty();
    }

    /** 写死地址的路由不经服务发现，没有灰度可言，也不把凭据交给注册中心以外的地址。 */
    @Test
    void aStaticRouteCarriesNoGrant() {
        client(ALICE).get().uri("/static/current").exchange().expectStatus().isOk();

        assertThat(STABLE.receivedRequests()).singleElement()
                .satisfies(request -> assertThat(request.headers().containsHeader(CanaryGrant.HEADER)).isFalse());
        assertThat(CANARY.receivedRequests()).isEmpty();
    }

    @Test
    void theRequestBodyReachesTheCanaryInstanceUnchanged() {
        byte[] body = ("--fixture\r\nContent-Disposition: form-data; name=\"file\"; filename=\"fixture.png\"\r\n"
                + "Content-Type: image/png\r\n\r\nSYNTHETIC_IMAGE_BYTES\r\n--fixture--\r\n").getBytes(StandardCharsets.UTF_8);
        MediaType multipart = MediaType.parseMediaType("multipart/form-data; boundary=fixture");
        client(ALICE).post().uri("/report/documents").contentType(multipart).bodyValue(body).exchange().expectStatus().isOk();

        assertThat(CANARY.receivedRequests()).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.headers().getContentType()).isEqualTo(multipart);
            assertThat(request.body()).containsExactly(body);
        });
    }

    /** 恰好一张凭据：签给这个服务，标签是当前标签，45 秒后到期（按整秒截断）。 */
    private static void assertGrant(StubBackend.ReceivedRequest request, String service, Instant before) {
        assertThat(request.headers().get(CanaryGrant.HEADER)).hasSize(1);
        CanaryGrant grant = CanaryGrant.verify(request.headers().getFirst(CanaryGrant.HEADER), SIGNING_KEY, Instant.now());
        assertThat(grant).as("网关签的凭据核对得过").isNotNull();
        assertThat(grant.service()).isEqualTo(service);
        assertThat(grant.tag()).isEqualTo("gray");
        assertThat(grant.expiresAt()).isBetween(before.plusSeconds(44), Instant.now().plusSeconds(45));
    }

    private static CanaryRules rules(Set<String> users, int percent) {
        return new CanaryRules(true, false, "gateway", "gray", SIGNING_KEY, Set.of("report", "absent"), users, percent);
    }

    private static String bearer(String subject, String loginName) {
        return "Bearer " + FakeKeycloak.get().bearerTokenFor(subject, loginName);
    }

    private WebTestClient client(String bearer) {
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port)
                .defaultHeader(HttpHeaders.AUTHORIZATION, bearer).build();
    }
}
