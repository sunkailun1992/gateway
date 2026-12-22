package com.kellen.config.resilience;

import com.kellen.config.security.FakeKeycloak;
import com.kellen.traffic.CanaryGrant;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关按上游服务熔断（设计稿“网关”一节）：真实网关、负载均衡与 Reactor Netty 转发，上游是 MockWebServer。缺省等响应头 300 毫秒，
 * 长接口 5 秒，打开 500 毫秒。
 *
 * <p>每个用例用自己的服务（目标）：熔断按目标和泳道各算各的，用例之间不互相带状态。要在打开期里断言“立刻拒绝”的几个目标另设较长的
 * 打开时长，免得机器慢时还没发出下一个请求就已转成试探；要等到试探状态的用例不靠睡眠，而是反复发长接口请求，直到它被放行
 * （试探状态下长接口放行，且结果不计入熔断）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.config.name=exposure-isolated", "spring.cloud.nacos.config.enabled=false",
        "spring.cloud.nacos.config.import-check.enabled=false", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.service-registry.auto-registration.enabled=false", "management.health.redis.enabled=false",
        "spring.cloud.loadbalancer.cache.enabled=false",
        "spring.cloud.gateway.server.webflux.httpclient.connect-timeout=2000",
        "spring.cloud.gateway.server.webflux.httpclient.response-timeout=300ms",
        "fleet.resilience.breaker.open-duration=500ms",
        "fleet.resilience.targets.stuck.breaker.open-duration=10s",
        "fleet.resilience.targets.longopen.breaker.open-duration=2s",
        "fleet.resilience.targets.cn.breaker.open-duration=10s",
        "traffic.governance.canary.enabled=true"
})
@TestPropertySource(properties = "fleet.resilience.mode=enforce")
@ActiveProfiles("exposure-it")
class GatewayBreakerIntegrationTest {

    private static final String SIGNING_KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

    private static final String BEARER = "Bearer " + FakeKeycloak.get().bearerToken();

    private static final String UNAVAILABLE = "服务暂时不可用，请稍后再试";

    /** 长接口在上游被放住，直到用例放行。 */
    private static final CountDownLatch UPLOAD_RECEIVED = new CountDownLatch(1);

    private static final CountDownLatch UPLOAD_RELEASE = new CountDownLatch(1);

    private static final CountDownLatch HANG_RECEIVED = new CountDownLatch(1);

    private static final MockWebServer WARM = upstream(request -> ok("warm"));

    private static final MockWebServer STUCK = upstream(request -> silent());

    private static final MockWebServer RECOVER = upstream(request -> switch (path(request)) {
        case "/documents" -> {
            UPLOAD_RECEIVED.countDown();
            await(UPLOAD_RELEASE);
            yield ok("uploaded");
        }
        case "/b" -> ok("recovered");
        default -> silent();
    });

    private static final MockWebServer LONG_OPEN = upstream(request -> switch (path(request)) {
        case "/documents" -> new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
        case "/b" -> ok("recovered");
        default -> silent();
    });

    private static final MockWebServer DOCS = upstream(request -> ok("docs").setHeadersDelay(1, TimeUnit.SECONDS));

    private static final MockWebServer ERRORS = upstream(request -> {
        int status = Integer.parseInt(path(request).substring(1));
        return new MockResponse().setResponseCode(status).setHeader("X-Upstream", "errors").setBody("upstream " + status);
    });

    private static final MockWebServer CUT = upstream(request -> new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));

    private static final MockWebServer CANCEL = upstream(request -> switch (path(request)) {
        case "/documents" -> ok("long");
        case "/hang" -> {
            HANG_RECEIVED.countDown();
            yield silent();
        }
        case "/ok" -> ok("ok");
        default -> silent();
    });

    private static final MockWebServer CN = upstream(request -> ok("stable"));

    private static final MockWebServer CN_CANARY = upstream(request -> silent());

    private static final MockWebServer OFF = upstream(request -> silent());

    /** {@link #REFUSED} 连着的监听端口：只为让那条连接建起来，不接受也不处理请求。 */
    private static final ServerSocketChannel REFUSED_PEER = loopbackListener();

    /** 占住一个端口但不监听：连上去立刻被拒，测试期间也不会被别的服务占去。 */
    private static final SocketChannel REFUSED = reservedPort(REFUSED_PEER);

    @LocalServerPort
    private int port;

    @Autowired
    private MeterRegistry meters;

    private WebTestClient client;

    @DynamicPropertySource
    static void upstreams(DynamicPropertyRegistry registry) {
        FakeKeycloak.register(registry);
        instance(registry, "warm", WARM);
        instance(registry, "stuck", STUCK);
        instance(registry, "recover", RECOVER);
        instance(registry, "longopen", LONG_OPEN);
        instance(registry, "docs", DOCS);
        instance(registry, "errors", ERRORS);
        registry.add("spring.cloud.discovery.client.simple.instances.refused[0].uri",
                () -> "http://127.0.0.1:" + REFUSED.socket().getLocalPort());
        instance(registry, "cut", CUT);
        instance(registry, "cancel", CANCEL);
        instance(registry, "cn", CN);
        instance(registry, "cn-canary-blue", CN_CANARY);
        instance(registry, "offstuck", OFF);
        registry.add("traffic.governance.canary.signing-key", () -> SIGNING_KEY);
        registry.add("traffic.governance.canary.routes.cn.blue", () -> "cn-canary-blue");
        Routes routes = new Routes(registry);
        for (String service : List.of("warm", "stuck", "errors", "refused", "cut", "nobody", "cn", "offstuck")) {
            routes.add(service, "Path=/" + service + "/**", null, null);
        }
        for (String service : List.of("recover", "longopen", "docs", "cancel")) {
            routes.add(service + "-upload", "Path=/" + service + "/documents", "POST", true);
        }
        routes.add("cancel-hang", "Path=/cancel/hang", null, false);
        for (String service : List.of("recover", "longopen", "docs", "cancel")) {
            routes.add(service, "Path=/" + service + "/**", null, null);
        }
    }

    @AfterAll
    static void stopUpstreams() throws IOException {
        UPLOAD_RELEASE.countDown();
        for (MockWebServer server : List.of(WARM, STUCK, RECOVER, LONG_OPEN, DOCS, ERRORS, CUT, CANCEL, CN, CN_CANARY, OFF)) {
            server.shutdown();
        }
        REFUSED.close();
        REFUSED_PEER.close();
    }

    @BeforeEach
    void setUp() {
        client = client(port);
        // 先走一遍令牌校验与转发，第一次取公钥、建连接的耗时不落在计时的用例里。
        client.get().uri("/warm/x").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("warm");
    }

    @Test
    void aStuckUpstreamAnswers504ThenFailsFast() {
        for (int i = 0; i < 5; i++) {
            expectError(client.get().uri("/stuck/a").exchange(), 504, "B0100", "处理超时，请稍后再试", null);
        }

        long started = System.nanoTime();
        EntityExchangeResult<byte[]> sixth = client.get().uri("/stuck/a").exchange().expectBody().returnResult();
        Duration took = Duration.ofNanos(System.nanoTime() - started);

        expectError(sixth, 503, "B0220", UNAVAILABLE, "10");
        assertThat(sixth.getResponseHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(took).as("打开后立刻拒绝（计划：100 毫秒内），远短于 300 毫秒的超时").isLessThan(Duration.ofMillis(100));
        assertThat(STUCK.getRequestCount()).as("第 6 次没有转发").isEqualTo(5);
    }

    @Test
    void itRecoversWhileAnUploadIsRunning() throws Exception {
        open("/recover/a");

        try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            CompletableFuture<HttpResponse<String>> upload = startUploadOnceHalfOpen(http);

            client.get().uri("/recover/b").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("recovered");
            client.get().uri("/recover/b").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("recovered");
            assertThat(upload).as("上传仍在等响应头").isNotDone();

            UPLOAD_RELEASE.countDown();
            HttpResponse<String> uploaded = upload.get(10, TimeUnit.SECONDS);
            assertThat(uploaded.statusCode()).isEqualTo(200);
            assertThat(uploaded.body()).isEqualTo("uploaded");
        }
    }

    @Test
    void longRoutesFailFastOnlyWhileOpen() {
        open("/longopen/a");
        int received = LONG_OPEN.getRequestCount();

        expectError(client.post().uri("/longopen/documents").exchange(), 503, "B0220", UNAVAILABLE, "2");
        assertThat(LONG_OPEN.getRequestCount()).as("打开时长接口不转发").isEqualTo(received);

        // 试探状态下放行长接口；它在上游断开（回 502），这次失败不计入熔断，熔断仍在试探状态。
        expectError(untilLongRoutePasses("/longopen/documents"), 502, "C0001", UNAVAILABLE, null);

        client.get().uri("/longopen/b").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("recovered");
        client.get().uri("/longopen/b").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("recovered");
    }

    @Test
    void getOnAnUploadPathUsesTheDefaultTimeout() {
        long started = System.nanoTime();
        expectError(client.get().uri("/docs/documents").exchange(), 504, "B0100", "处理超时，请稍后再试", null);
        Duration getTook = Duration.ofNanos(System.nanoTime() - started);

        started = System.nanoTime();
        client.post().uri("/docs/documents").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("docs");
        Duration postTook = Duration.ofNanos(System.nanoTime() - started);

        assertThat(getTook).as("GET 用缺省的 300 毫秒").isLessThan(Duration.ofMillis(900));
        assertThat(postTook).as("POST 是长接口，等到上游 1 秒后的响应头").isGreaterThanOrEqualTo(Duration.ofMillis(900));
    }

    @Test
    void upstreamErrorsPassThroughAndNeverOpen() {
        for (int status : List.of(500, 502, 503, 504)) {
            for (int i = 0; i < 10; i++) {
                client.get().uri("/errors/" + status).exchange()
                        .expectStatus().isEqualTo(status)
                        .expectHeader().valueEquals("X-Upstream", "errors")
                        .expectHeader().doesNotExist(HttpHeaders.RETRY_AFTER)
                        .expectBody(String.class).isEqualTo("upstream " + status);
            }
        }

        assertThat(ERRORS.getRequestCount()).as("40 个请求都转发了，熔断没有打开").isEqualTo(40);
    }

    @Test
    void aRefusedConnectionAnswers503() {
        EntityExchangeResult<byte[]> refused = expectError(client.get().uri("/refused/a").exchange(), 503, "C0001", UNAVAILABLE, "5");

        assertThat(refused.getResponseHeaders().getCacheControl()).isEqualTo("no-store");
    }

    @Test
    void aCutConnectionAnswers502() {
        expectError(client.get().uri("/cut/a").exchange(), 502, "C0001", UNAVAILABLE, null);

        assertThat(CUT.getRequestCount()).isEqualTo(1);
    }

    @Test
    void aMissingInstanceAnswers503() {
        for (int i = 0; i < 10; i++) {
            expectError(client.get().uri("/nobody/a").exchange(), 503, "C0001", UNAVAILABLE, "5");
        }
    }

    @Test
    void aCancelledRequestGivesTheProbeBack() throws Exception {
        open("/cancel/a");
        EntityExchangeResult<byte[]> passed = untilLongRoutePasses("/cancel/documents");
        assertThat(passed.getStatus().value()).as("试探状态下长接口放行").isEqualTo(200);
        assertThat(body(passed)).isEqualTo("long");

        try (Socket browser = new Socket(InetAddress.getLoopbackAddress(), port)) {
            OutputStream out = browser.getOutputStream();
            out.write(("GET /cancel/hang HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nAuthorization: " + BEARER + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertThat(HANG_RECEIVED.await(5, TimeUnit.SECONDS)).as("试探请求已转发到上游").isTrue();
            expectError(client.get().uri("/cancel/ok").exchange(), 503, "B0220", UNAVAILABLE, "1");
        }

        // 浏览器断开：试探名额还回去，后面的请求接着试探并恢复。机器慢时取消传到网关要一点时间，期间的请求照常被拒。
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        int status;
        do {
            EntityExchangeResult<byte[]> next = client.get().uri("/cancel/ok").exchange().expectBody().returnResult();
            status = next.getStatus().value();
            if (status != 200) {
                expectError(next, 503, "B0220", UNAVAILABLE, "1");
                pause();
            }
        } while (status != 200 && System.nanoTime() < deadline);
        assertThat(status).as("名额还回去后下一个请求接着试探").isEqualTo(200);
        client.get().uri("/cancel/ok").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("ok");
        // 取消要是计成失败，试探就失败了，熔断会再打开一次；打开时长只有 500 毫秒，上面的循环照样等得到 200，只看状态码分不出来。
        assertThat(transitions("cancel", "open")).as("取消不计失败，熔断只在开头打开过一次").isEqualTo(1);
    }

    @Test
    void canaryAndStableAreSeparate() {
        String grant = CanaryGrant.issue("cn", "blue", Instant.now().plusSeconds(60), SIGNING_KEY);
        for (int i = 0; i < 5; i++) {
            expectError(client.get().uri("/cn/a").header(CanaryGrant.HEADER, grant).exchange(), 504, "B0100",
                    "处理超时，请稍后再试", null);
        }

        expectError(client.get().uri("/cn/a").header(CanaryGrant.HEADER, grant).exchange(), 503, "B0220", UNAVAILABLE, "10");
        for (int i = 0; i < 3; i++) {
            client.get().uri("/cn/a").exchange().expectStatus().isOk().expectBody(String.class).isEqualTo("stable");
        }

        assertThat(CN_CANARY.getRequestCount()).isEqualTo(5);
        assertThat(CN.getRequestCount()).isEqualTo(3);
    }

    /** {@code mode: off}：熔断不统计、不拒绝，超时照样回 504 JSON。 */
    @Nested
    @TestPropertySource(properties = "fleet.resilience.mode=off")
    class WithTheBreakerOff {

        @LocalServerPort
        private int offPort;

        @Test
        void timeoutsAnswerJsonEvenWhenTheBreakerIsOff() {
            WebTestClient off = client(offPort);
            for (int i = 0; i < 6; i++) {
                long started = System.nanoTime();
                expectError(off.get().uri("/offstuck/a").exchange(), 504, "B0100", "处理超时，请稍后再试", null);
                assertThat(Duration.ofNanos(System.nanoTime() - started)).as("第 %d 次等满超时", i + 1)
                        .isGreaterThanOrEqualTo(Duration.ofMillis(250));
            }

            assertThat(OFF.getRequestCount()).isEqualTo(6);
        }
    }

    /** 熔断状态变化次数（fleet-resilience 的指标，按目标、稳定泳道与状态）。 */
    private double transitions(String target, String state) {
        Counter counter = meters.find("fleet.resilience.transitions").tag("target", target).tag("lane", "stable").tag("state", state)
                .counter();
        assertThat(counter).as("fleet.resilience.transitions{target=%s,state=%s}", target, state).isNotNull();
        return counter.count();
    }

    /** 连续 5 次等不到响应头，熔断打开。 */
    private void open(String path) {
        for (int i = 0; i < 5; i++) {
            expectError(client.get().uri(path).exchange(), 504, "B0100", "处理超时，请稍后再试", null);
        }
    }

    /**
     * 反复发长接口请求，直到不再因熔断打开被拒，返回放行的那一次：长接口在试探状态下放行，结果不计入熔断，用它等到试探状态不影响熔断。
     */
    private EntityExchangeResult<byte[]> untilLongRoutePasses(String path) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (true) {
            EntityExchangeResult<byte[]> result = client.post().uri(path).exchange().expectBody().returnResult();
            if (result.getStatus().value() != 503 || !body(result).contains("\"B0220\"")) {
                return result;
            }
            assertThat(System.nanoTime()).as("5 秒内转成试探").isLessThan(deadline);
            pause();
        }
    }

    /** 熔断转成试探后发出上传，上游收到它（正在等响应头）时返回；打开期里发出的会被立刻拒绝，稍后重发。 */
    private CompletableFuture<HttpResponse<String>> startUploadOnceHalfOpen(HttpClient http) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        CompletableFuture<HttpResponse<String>> upload = http.sendAsync(upload(), HttpResponse.BodyHandlers.ofString());
        while (!UPLOAD_RECEIVED.await(20, TimeUnit.MILLISECONDS)) {
            if (upload.isDone()) {
                assertThat(upload.get().statusCode()).as("打开期里的上传被拒").isEqualTo(503);
                assertThat(upload.get().body()).contains("B0220");
                pause();
                upload = http.sendAsync(upload(), HttpResponse.BodyHandlers.ofString());
            }
            assertThat(System.nanoTime()).as("5 秒内转成试探").isLessThan(deadline);
        }
        return upload;
    }

    private HttpRequest upload() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/recover/documents"))
                .header(HttpHeaders.AUTHORIZATION, BEARER).timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString("file")).build();
    }

    private static WebTestClient client(int port) {
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port)
                .defaultHeader(HttpHeaders.AUTHORIZATION, BEARER).responseTimeout(Duration.ofSeconds(15)).build();
    }

    private static EntityExchangeResult<byte[]> expectError(WebTestClient.ResponseSpec response, int status, String code,
                                                            String message, String retryAfter) {
        return expectError(response.expectBody().returnResult(), status, code, message, retryAfter);
    }

    /** 统一出错响应：状态码、JSON、业务码与提示、{@code Retry-After}（空表示不带）。 */
    private static EntityExchangeResult<byte[]> expectError(EntityExchangeResult<byte[]> result, int status, String code,
                                                            String message, String retryAfter) {
        String body = body(result);
        assertThat(result.getStatus().value()).as(body).isEqualTo(status);
        assertThat(result.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(result.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo(retryAfter);
        assertThat(body).isEqualTo("{\"success\":false,\"code\":\"" + code + "\",\"data\":null,\"errorMessage\":\"" + message + "\"}");
        return result;
    }

    private static String body(EntityExchangeResult<byte[]> result) {
        byte[] body = result.getResponseBody();
        return body == null ? "" : new String(body, StandardCharsets.UTF_8);
    }

    private static void instance(DynamicPropertyRegistry registry, String service, MockWebServer server) {
        registry.add("spring.cloud.discovery.client.simple.instances." + service + "[0].uri",
                () -> "http://127.0.0.1:" + server.getPort());
    }

    private static MockWebServer upstream(Function<RecordedRequest, MockResponse> answer) {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return answer.apply(request);
            }
        });
        try {
            server.start(InetAddress.getLoopbackAddress(), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return server;
    }

    private static String path(RecordedRequest request) {
        return request.getRequestUrl() == null ? "" : request.getRequestUrl().encodedPath();
    }

    private static MockResponse ok(String body) {
        return new MockResponse().setResponseCode(200).setBody(body);
    }

    /** 收下请求，不回响应头，连接不断。 */
    private static MockResponse silent() {
        return new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void pause() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * 本机一个占住、但没有监听的端口：连接被拒；占着它的是一条连到 {@code peer} 的连接，端口不会被测试期间新起的服务拿到。
     * 不能只绑定、不连接：Linux 对这种端口回 RST，macOS 却把连接请求直接丢掉，请求只能等到超时。已经连上的套接字不接新连接，
     * 两个系统都立刻回 RST。
     */
    private static SocketChannel reservedPort(ServerSocketChannel peer) {
        try {
            SocketChannel channel = SocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            channel.connect(peer.getLocalAddress());
            return channel;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 回环地址上的临时监听端口：握手由内核完成，连接留在队列里，用例不用接受。 */
    private static ServerSocketChannel loopbackListener() {
        try {
            return ServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 按线上 {@code gateway-spring.yaml} 的写法加路由：去掉第一段前缀后按服务名负载均衡转发；长接口用路由元数据另设等响应头的时长。 */
    private static final class Routes {

        private final DynamicPropertyRegistry registry;

        private int index;

        Routes(DynamicPropertyRegistry registry) {
            this.registry = registry;
        }

        /**
         * @param id          路由 ID，也决定目标服务（{@code -upload}、{@code -hang} 之前的部分）
         * @param path        路径断言
         * @param method      方法断言，空表示不限
         * @param longRunning 空表示用缺省超时；{@code true} 是长接口（5 秒、不计入熔断）；{@code false} 只把超时放到 5 秒
         */
        void add(String id, String path, String method, Boolean longRunning) {
            int order = index++;
            String route = "spring.cloud.gateway.server.webflux.routes[" + order + "]";
            String service = id.contains("-upload") || id.contains("-hang") ? id.substring(0, id.indexOf('-')) : id;
            registry.add(route + ".id", () -> id);
            registry.add(route + ".uri", () -> "lb://" + service);
            registry.add(route + ".order", () -> order);
            registry.add(route + ".predicates[0]", () -> path);
            if (method != null) {
                registry.add(route + ".predicates[1]", () -> "Method=" + method);
            }
            registry.add(route + ".filters[0]", () -> "StripPrefix=1");
            if (longRunning != null) {
                registry.add(route + ".metadata.response-timeout", () -> "5000");
                if (longRunning) {
                    registry.add(route + ".metadata.long-running", () -> "true");
                }
            }
        }
    }
}
