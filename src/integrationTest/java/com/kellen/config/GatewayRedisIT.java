package com.kellen.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 网关接真实 Redis 时的限流与 Redis 故障（设计稿“限流”“出错时回什么”）：Redis 是 CI 里起的容器（{@link SharedRedis}），
 * 中间隔着 Toxiproxy 造卡住（回复全丢、连接不断）与断开。本机没有 Docker 时整类跳过，CI 的汇总检查不许跳过。
 *
 * <p>与线上同一套：命令超时 1 秒、连接 2 秒（Nacos {@code redis.yaml}）；缺省过滤器按 Nacos {@code gateway-spring.yaml} 的顺序与参数
 * （每秒补充 10 个、容量 20、每个请求 1 个，按 {@code #{@userKeyResolver}} 计数，超过限流抛 429 交给统一出错处理），后面接
 * {@code TokenRelay} 与去掉 Cookie。请求带假 Keycloak 签的 Bearer 令牌，每个用例用自己的令牌主体，额度互不影响。限流按 Redis 的整秒补令牌，
 * 超限的用例按发前发后读到的 Redis 时间算最多放行多少（{@link #overflow(String)}），结论不随发得快慢变。</p>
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
        "spring.cloud.gateway.server.webflux.default-filters[0].args[redis-rate-limiter.replenishRate]=" + GatewayRedisIT.REPLENISH_RATE,
        "spring.cloud.gateway.server.webflux.default-filters[0].args[redis-rate-limiter.burstCapacity]=" + GatewayRedisIT.CAPACITY,
        "spring.cloud.gateway.server.webflux.default-filters[0].args[redis-rate-limiter.requestedTokens]=1",
        "spring.cloud.gateway.server.webflux.default-filters[0].args[key-resolver]=#{@userKeyResolver}",
        "spring.cloud.gateway.server.webflux.default-filters[1]=TokenRelay",
        "spring.cloud.gateway.server.webflux.default-filters[2]=RemoveRequestHeader=Cookie"})
@ActiveProfiles("exposure-it")
@Testcontainers(disabledWithoutDocker = true)
class GatewayRedisIT {

    /** 令牌桶容量，与 Nacos {@code gateway-spring.yaml} 的 {@code burstCapacity} 一致（类上的注解要用，不能是 private）。 */
    static final int CAPACITY = 20;

    /** 每秒补充的令牌数，与 Nacos {@code gateway-spring.yaml} 的 {@code replenishRate} 一致（类上的注解要用）。 */
    static final int REPLENISH_RATE = 10;

    /** 一轮同时发出的请求数：令牌桶容量的两倍。 */
    private static final int BURST = 2 * CAPACITY;

    /** 最多发几轮：正常一轮就比令牌桶能放行的多；发满还不够，说明网关每秒处理不到 {@value #REPLENISH_RATE} 个请求。 */
    private static final int MAX_ROUNDS = 5;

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

    /** 回 503 的那行 WARN 记在统一出错处理的日志器下（{@code GatewayErrorHandler} 不在本包，按名字取）。 */
    private static final String ERROR_HANDLER_LOGGER = "com.kellen.config.resilience.GatewayErrorHandler";

    private static final FakeKeycloak KEYCLOAK = FakeKeycloak.get();

    private static StubBackend backend;

    private static SharedRedis redis;

    @LocalServerPort
    private int port;

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private ReactiveStringRedisTemplate redisTemplate;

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
        Overflow overflow = overflow(bearer());

        report("同一用户同时发 " + overflow.sent() + " 个请求，跨过 " + overflow.seconds() + " 个整秒，" + overflow.limited() + " 个回 429");
        assertThat(overflow.answers()).extracting(answer -> answer.getStatusCode().value()).containsOnly(200, 429);
        assertThat(overflow.passed()).as("令牌桶最多放行 %s + %s × 跨过的整秒数，多发的都回 429", CAPACITY, REPLENISH_RATE)
                .isLessThanOrEqualTo(overflow.allowedAtMost());
        assertThat(overflow.answers()).filteredOn(answer -> answer.getStatusCode().value() == 429).allSatisfy(GatewayRedisIT::isLimited);
    }

    @Test
    void twoUsersHaveTheirOwnQuota() {
        Overflow first = overflow(bearer());
        List<ResponseEntity<String>> second = burst(bearer(), WITHIN_CAPACITY);

        report("甲发 " + first.sent() + " 个，" + first.limited() + " 个回 429；乙接着发 " + WITHIN_CAPACITY + " 个");
        assertThat(first.limited()).as("甲用完了额度").isPositive();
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

    /**
     * 故障下连发几个请求：每个都在时限内回 503，上游一个请求都没收到，限流来源的计数加上同样的数；每个被拒的请求记一行 WARN，
     * 末尾是最里层异常的类名（官方限流器自己那条带堆栈的出错日志在线上关掉了，查原因靠这一行）。
     */
    private void refusedWhile(String fault, Fault apply) throws IOException {
        String bearer = bearer();
        double before = unavailable("rate_limiter");
        Logger handlerLog = (Logger) LoggerFactory.getLogger(ERROR_HANDLER_LOGGER);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        apply.run();

        handlerLog.addAppender(logged);
        try {
            for (int index = 1; index <= FAULTED_REQUESTS; index++) {
                long started = System.nanoTime();
                ResponseEntity<String> answer = get(bearer);
                Duration took = since(started);

                report(fault + "时第 " + index + " 个请求 " + took.toMillis() + " 毫秒回 " + answer.getStatusCode().value());
                isRefused(answer);
                assertThat(took).as("1.5 秒内回 503").isLessThan(REFUSAL_BOUND);
            }
        } finally {
            handlerLog.detachAppender(logged);
        }

        assertThat(backend.receivedPaths()).as("上游一个请求都没收到").isEmpty();
        assertThat(unavailable("rate_limiter") - before).isEqualTo(FAULTED_REQUESTS);
        List<String> refusals;
        synchronized (logged) {
            refusals = logged.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(line -> line.startsWith("限流用的 Redis 不可用，回 503：")).toList();
        }
        report(fault + "时回 503 的日志 " + refusals.size() + " 行，末尾记的是 "
                + refusals.stream().map(line -> line.substring(line.lastIndexOf('，') + 1)).distinct().toList());
        assertThat(refusals).as(fault + "时每个被拒的请求一行 WARN，带最里层异常的类名")
                .hasSize(FAULTED_REQUESTS)
                .allSatisfy(line -> assertThat(line).matches("限流用的 Redis 不可用，回 503：路由 \\S+，(?!未知$)[A-Za-z0-9_$]+"));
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

    /**
     * 同一用户一轮一轮同时发请求，直到发出的比令牌桶最多能放行的还多。
     *
     * <p>限流脚本用 Redis 的时间补令牌，只取整秒（{@code redis.call('TIME')[1]}）：每跨过一个整秒补 {@value #REPLENISH_RATE} 个，
     * 补多少只看跨过几个整秒。一轮请求拖过 1 秒、跨过两个整秒，令牌桶连补两次，{@value #BURST} 个都可能放行，一个 429 都没有。
     * 所以发之前、每轮发完各读一次 Redis 的时间：令牌桶最多放行 {@value #CAPACITY} + {@value #REPLENISH_RATE} × 跨过的整秒数，
     * 发出的比这个数多，就一定有请求回 429。正常一轮就够。</p>
     */
    private Overflow overflow(String bearer) {
        long first = redisSecond();
        List<ResponseEntity<String>> answers = new ArrayList<>();
        Overflow overflow;
        int rounds = 0;
        do {
            answers.addAll(burst(bearer, BURST));
            rounds++;
            overflow = new Overflow(answers, redisSecond() - first);
        } while (overflow.sent() <= overflow.allowedAtMost() && rounds < MAX_ROUNDS);
        assertThat(overflow.sent()).as("发了 %s 轮还不比令牌桶能放行的多：网关每秒处理不到 %s 个请求", rounds, REPLENISH_RATE)
                .isGreaterThan(overflow.allowedAtMost());
        return overflow;
    }

    /** Redis 当前时间的整秒数，与限流脚本取的一样。 */
    private long redisSecond() {
        Long second = redisTemplate.execute(connection -> connection.serverCommands().time(TimeUnit.SECONDS)).single()
                .block(Duration.ofSeconds(5));
        assertThat(second).as("Redis 的时间").isNotNull();
        return second;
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

    /** 同一用户发出的请求与回答，以及这期间 Redis 跨过的整秒数。 */
    private record Overflow(List<ResponseEntity<String>> answers, long seconds) {

        private Overflow {
            answers = List.copyOf(answers);
        }

        long sent() {
            return answers.size();
        }

        /** 令牌桶最多放行的数：开始至多是满的，每跨过一个整秒至多补满一次的量。 */
        long allowedAtMost() {
            return CAPACITY + REPLENISH_RATE * seconds;
        }

        long passed() {
            return count(200);
        }

        long limited() {
            return count(429);
        }

        private long count(int status) {
            return answers.stream().filter(answer -> answer.getStatusCode().value() == status).count();
        }
    }

    /** 在代理上加一种故障。 */
    @FunctionalInterface
    private interface Fault {

        void run() throws IOException;
    }
}
