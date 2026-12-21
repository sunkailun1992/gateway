package com.kellen.config;

import com.jayway.jsonpath.JsonPath;
import com.kellen.config.security.FakeKeycloak;
import com.kellen.test.containers.SharedRedis;
import com.kellen.test.containers.TestSecrets;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Flux;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 网关接真实 Redis 时的限流与 Redis 故障（设计稿“限流”“出错时回什么”）：Redis 是 CI 里起的容器（{@link SharedRedis}），
 * 中间隔着 Toxiproxy 造卡住（回复全丢、连接不断）与断开。本机没有 Docker 时整类跳过，CI 的汇总检查不许跳过。
 *
 * <p>与线上同一套：命令超时 1 秒、连接 2 秒（Nacos {@code redis.yaml}）；缺省过滤器按 Nacos {@code gateway-spring.yaml} 的顺序与参数
 * （每秒补充 10 个、容量 20、每个请求 1 个，按 {@code #{@userKeyResolver}} 计数，超过限流抛 429 交给统一出错处理），后面接
 * {@code TokenRelay} 与去掉 Cookie。请求带假 Keycloak 签的 Bearer 令牌，每个用例用自己的令牌主体，额度互不影响。</p>
 *
 * <p>Redis 出故障时，限流取不到结果回 503 {@code C0230}（不放行，上游收不到请求），读不到会话同样回 503；两种按来源计数，
 * 告警 {@code FleetGatewayRedisUnavailable} 看的就是这个计数器。每个用例开始先等一个请求通过（前一个用例的故障去掉后，
 * Redis 客户端要重连），结束时去掉故障。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.name=gateway-redis-it-isolated", "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false", "server.address=127.0.0.1",
        "spring.data.redis.timeout=1s", "spring.data.redis.connect-timeout=2s",
        "spring.cloud.gateway.server.webflux.filter.request-rate-limiter.throw-on-limit=true",
        "spring.cloud.gateway.server.webflux.default-filters[0].name=RequestRateLimiter",
        "spring.cloud.gateway.server.webflux.default-filters[0].args[redis-rate-limiter.replenishRate]=10",
        "spring.cloud.gateway.server.webflux.default-filters[0].args[redis-rate-limiter.burstCapacity]=20",
        "spring.cloud.gateway.server.webflux.default-filters[0].args[redis-rate-limiter.requestedTokens]=1",
        "spring.cloud.gateway.server.webflux.default-filters[0].args[key-resolver]=#{@userKeyResolver}",
        "spring.cloud.gateway.server.webflux.default-filters[1]=TokenRelay",
        "spring.cloud.gateway.server.webflux.default-filters[2]=RemoveRequestHeader=Cookie"})
@ActiveProfiles("exposure-it")
@Testcontainers(disabledWithoutDocker = true)
class GatewayRedisIT {

    /** 一口气发的请求数：超过令牌桶容量 20 一倍，发完之前补充的令牌远不够。 */
    private static final int BURST = 40;

    /** 不到容量的一批请求：额度没被别人用掉时应全部放行。 */
    private static final int WITHIN_CAPACITY = 10;

    /** 每种故障下连发几个请求，每个都要单独满足时限。 */
    private static final int FAULTED_REQUESTS = 3;

    /** 故障时一个请求最多等多久就该回 503：Redis 命令超时 1 秒，再留 0.5 秒余量。 */
    private static final Duration REFUSAL_BOUND = Duration.ofMillis(1500);

    /** 故障去掉后最多多久恢复放行。 */
    private static final Duration RECOVERY_BOUND = Duration.ofSeconds(10);

    /** 网关的会话 Cookie（{@code GatewaySecurityConfig.SESSION_COOKIE}）。 */
    private static final String SESSION_COOKIE = "__Host-SESSION";

    private static final String REDIS_UNAVAILABLE = "fleet.gateway.redis.unavailable";

    private static final FakeKeycloak KEYCLOAK = FakeKeycloak.get();

    private static StubBackend backend;

    private static SharedRedis redis;

    @LocalServerPort
    private int port;

    @Autowired
    private MeterRegistry meters;

    private ConnectionProvider connections;

    private WebClient client;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        redis = SharedRedis.shared();
        backend = StubBackend.start();
        KEYCLOAK.reset();
        FakeKeycloak.register(registry);
        registry.add("spring.data.redis.host", redis::host);
        registry.add("spring.data.redis.port", redis::proxiedPort);
        registry.add("spring.data.redis.password", redis::password);
        backend.registerReportRoute(registry);
    }

    @AfterAll
    static void stopBackend() {
        if (backend != null) {
            backend.stop();
        }
    }

    @BeforeEach
    void connect() {
        // 一口气的请求各占一条连接，不在客户端排队。
        connections = ConnectionProvider.builder("gateway-redis-it").maxConnections(BURST).build();
        client = WebClient.builder().baseUrl("http://127.0.0.1:" + port)
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create(connections).responseTimeout(Duration.ofSeconds(20))))
                .build();
        awaitPasses(bearer(), "开始前");
        backend.clear();
    }

    @AfterEach
    void heal() {
        redis.heal();
        connections.dispose();
    }

    @Test
    void aBurstBeyondTwentyIsLimited() {
        List<ResponseEntity<String>> answers = burst(bearer(), BURST);

        report("同一用户一口气 " + BURST + " 个请求，" + limited(answers) + " 个回 429");
        assertThat(answers).extracting(answer -> answer.getStatusCode().value()).containsOnly(200, 429);
        assertThat(answers).filteredOn(answer -> answer.getStatusCode().value() == 429).allSatisfy(GatewayRedisIT::isLimited);
    }

    @Test
    void twoUsersHaveTheirOwnQuota() {
        List<ResponseEntity<String>> first = burst(bearer(), BURST);
        List<ResponseEntity<String>> second = burst(bearer(), WITHIN_CAPACITY);

        assertThat(first).as("甲用完了额度").extracting(answer -> answer.getStatusCode().value()).contains(429);
        assertThat(second).as("乙有自己的一份额度").extracting(answer -> answer.getStatusCode().value()).containsOnly(200);
    }

    @Test
    void aStuckRedisIsRefused() throws IOException {
        refusedWhile("卡住", this::stick);
    }

    @Test
    void aCutRedisIsRefused() throws IOException {
        refusedWhile("断开", () -> redis.proxy().disable());
    }

    /** 读不到会话：卡住与断开时都在时限内回 503，记在会话来源上（读会话就失败了，没走到限流），上游收不到请求。 */
    @Test
    void anUnreadableSessionAnswers503() throws IOException {
        unreadableSession("卡住", this::stick);
        redis.heal();
        awaitPasses(bearer(), "卡住去掉后");
        backend.clear();

        unreadableSession("断开", () -> redis.proxy().disable());
    }

    /** 卡住、断开各来一次：先确认回 503，{@link SharedRedis#heal()} 后限定时间内又放行。 */
    @Test
    void itWorksAgainAfterHealing() throws IOException {
        String bearer = bearer();

        stick();
        isRefused(get(bearer));
        redis.heal();
        awaitPasses(bearer, "卡住去掉后");

        redis.proxy().disable();
        isRefused(get(bearer));
        redis.heal();
        awaitPasses(bearer, "断开去掉后");
    }

    /** 故障下连发几个请求：每个都在时限内回 503，上游一个请求都没收到，限流来源的计数加上同样的数。 */
    private void refusedWhile(String fault, Fault apply) throws IOException {
        String bearer = bearer();
        double before = unavailable("rate_limiter");
        apply.run();

        for (int index = 1; index <= FAULTED_REQUESTS; index++) {
            long started = System.nanoTime();
            ResponseEntity<String> answer = get(bearer);
            Duration took = since(started);

            report(fault + "时第 " + index + " 个请求 " + took.toMillis() + " 毫秒回 " + answer.getStatusCode().value());
            isRefused(answer);
            assertThat(took).as("1.5 秒内回 503").isLessThan(REFUSAL_BOUND);
        }

        assertThat(backend.receivedPaths()).as("上游一个请求都没收到").isEmpty();
        assertThat(unavailable("rate_limiter") - before).isEqualTo(FAULTED_REQUESTS);
    }

    /** 加上故障后带会话 Cookie 发一个请求：时限内回 503，会话来源的计数加 1、限流来源不变，上游收不到。 */
    private void unreadableSession(String fault, Fault apply) throws IOException {
        double sessions = unavailable("session");
        double limiter = unavailable("rate_limiter");
        apply.run();

        long started = System.nanoTime();
        ResponseEntity<String> answer = withSession(TestSecrets.token(16));
        Duration took = since(started);

        report(fault + "时读会话 " + took.toMillis() + " 毫秒回 " + answer.getStatusCode().value());
        isRefused(answer);
        assertThat(took).as("1.5 秒内回 503").isLessThan(REFUSAL_BOUND);
        assertThat(unavailable("session") - sessions).isEqualTo(1);
        assertThat(unavailable("rate_limiter") - limiter).as("读会话就失败了，没走到限流").isZero();
        assertThat(backend.receivedPaths()).as("上游一个请求都没收到").isEmpty();
    }

    private void stick() throws IOException {
        redis.proxy().toxics().timeout("stuck", ToxicDirection.DOWNSTREAM, 0);
    }

    /** 一个新的用户：令牌主体每次随机，额度从满的开始。 */
    private static String bearer() {
        return "Bearer " + KEYCLOAK.bearerTokenFor(TestSecrets.name("user-"));
    }

    private ResponseEntity<String> get(String bearer) {
        return client.get().uri("/report/x").header(HttpHeaders.AUTHORIZATION, bearer).accept(MediaType.APPLICATION_JSON)
                .exchangeToMono(response -> response.toEntity(String.class)).block();
    }

    /** 带会话 Cookie 的页面 XHR 请求（不带 Bearer，走会话链，先按 Cookie 从 Redis 读会话）。 */
    private ResponseEntity<String> withSession(String sessionId) {
        return client.get().uri("/report/x").cookie(SESSION_COOKIE, sessionId).header("X-Requested-With", "XMLHttpRequest")
                .accept(MediaType.APPLICATION_JSON).exchangeToMono(response -> response.toEntity(String.class)).block();
    }

    /** 同时发出 {@code count} 个请求，等全部回来。 */
    private List<ResponseEntity<String>> burst(String bearer, int count) {
        return Flux.range(0, count)
                .flatMap(index -> client.get().uri("/report/x").header(HttpHeaders.AUTHORIZATION, bearer).accept(MediaType.APPLICATION_JSON)
                        .exchangeToMono(response -> response.toEntity(String.class)), count)
                .collectList().block(Duration.ofSeconds(60));
    }

    private void awaitPasses(String bearer, String moment) {
        long started = System.nanoTime();
        await().atMost(RECOVERY_BOUND).pollInterval(Duration.ofMillis(100)).ignoreExceptions()
                .untilAsserted(() -> passes(get(bearer)));
        report(moment + " " + since(started).toMillis() + " 毫秒放行");
    }

    private static void passes(ResponseEntity<String> answer) {
        assertThat(answer.getStatusCode().value()).isEqualTo(200);
        assertThat(answer.getBody()).isEqualTo("stub:/x");
    }

    /** 超过限流：429 {@code A0501}，一秒后再试，不缓存，统一的 JSON。 */
    private static void isLimited(ResponseEntity<String> answer) {
        assertThat(answer.getStatusCode().value()).isEqualTo(429);
        assertThat(answer.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(answer.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(MediaType.APPLICATION_JSON.isCompatibleWith(answer.getHeaders().getContentType())).isTrue();
        assertThat(JsonPath.<String>read(answer.getBody(), "$.code")).isEqualTo("A0501");
    }

    /** Redis 不可用：503 {@code C0230}，五秒后再试，不缓存，统一的 JSON。 */
    private static void isRefused(ResponseEntity<String> answer) {
        assertThat(answer.getStatusCode().value()).isEqualTo(503);
        assertThat(answer.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
        assertThat(answer.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(MediaType.APPLICATION_JSON.isCompatibleWith(answer.getHeaders().getContentType())).isTrue();
        assertThat(JsonPath.<Boolean>read(answer.getBody(), "$.success")).isFalse();
        assertThat(JsonPath.<String>read(answer.getBody(), "$.code")).isEqualTo("C0230");
    }

    private static long limited(List<ResponseEntity<String>> answers) {
        return answers.stream().filter(answer -> answer.getStatusCode().value() == 429).count();
    }

    /** Redis 不可用的计数（启动时就以 0 登记）。 */
    private double unavailable(String source) {
        Counter counter = meters.find(REDIS_UNAVAILABLE).tag("source", source).counter();
        assertThat(counter).as(REDIS_UNAVAILABLE + "{source=" + source + "}").isNotNull();
        return counter.count();
    }

    /** 实测值打一行：构建把以“实测 ”开头的标准输出转到构建日志，CI 日志里看得到。 */
    private static void report(String measurement) {
        System.out.println("实测 GatewayRedisIT " + measurement);
    }

    private static Duration since(long startedNanos) {
        return Duration.ofNanos(System.nanoTime() - startedNanos);
    }

    /** 在代理上加一种故障。 */
    @FunctionalInterface
    private interface Fault {

        void run() throws IOException;
    }
}
