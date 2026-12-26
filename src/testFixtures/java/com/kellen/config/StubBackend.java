package com.kellen.config;

import com.sun.net.httpserver.HttpServer;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 网关集成测试用的假后端：任意路径都返回 200 和 {@code stub:<后端收到的路径>}，并记录收到的路径。
 *
 * <p>被网关拦截的请求不应出现在 {@link #receivedPaths()} 中，以此证明拦截发生在转发之前。单元测试与容器测试共用（测试夹具源码集）。</p>
 *
 * <p>每个响应都带 {@code Connection: close}（测试规范“测试稳定性”）：网关不复用到假后端的连接，结果不依赖 JDK {@code HttpServer}
 * 回收 keep-alive 连接的时序。这是逐跳头，网关不会转给客户端。</p>
 */
public final class StubBackend {

    private final HttpServer server;

    private final List<ReceivedRequest> receivedRequests = new CopyOnWriteArrayList<>();
    private final List<String> receivedPaths = new CopyOnWriteArrayList<>();
    private final List<String> receivedAuthorizations = new CopyOnWriteArrayList<>();
    private volatile Map<String, List<String>> responseHeaders = Map.of();

    private StubBackend(HttpServer server) {
        this.server = server;
    }

    /**
     * 在回环地址的空闲端口上启动。
     *
     * @return 假后端
     */
    public static StubBackend start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            StubBackend backend = new StubBackend(server);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getRawPath();
                backend.receivedPaths.add(path);
                HttpHeaders headers = new HttpHeaders();
                exchange.getRequestHeaders().forEach(headers::addAll);
                backend.receivedRequests.add(new ReceivedRequest(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        HttpHeaders.readOnlyHttpHeaders(headers), exchange.getRequestBody().readAllBytes()));
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (authorization != null) backend.receivedAuthorizations.add(authorization);
                exchange.getResponseHeaders().set("Connection", "close");
                backend.responseHeaders.forEach((name, values) -> exchange.getResponseHeaders().put(name, values));
                byte[] body = ("stub:" + path).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            return backend;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /**
     * 按线上 {@code gateway-spring.yaml} 的写法注册 report 路由：{@code /report/**} 去掉前缀后转发到假后端。
     *
     * @param registry 动态属性
     */
    public void registerReportRoute(DynamicPropertyRegistry registry) {
        String route = "spring.cloud.gateway.server.webflux.routes[0]";
        registry.add(route + ".id", () -> "report");
        registry.add(route + ".uri", () -> "http://127.0.0.1:" + server.getAddress().getPort());
        registry.add(route + ".predicates[0]", () -> "Path=/report/**");
        registry.add(route + ".filters[0]", () -> "RewritePath=/report/(?<segment>.*), /$\\{segment}");
    }

    /**
     * 收到的路径（去掉网关前缀之后）。
     *
     * @return 路径，按收到的先后
     */
    public List<String> receivedPaths() {
        return receivedPaths;
    }

    /**
     * 假后端地址。
     *
     * @return {@code http://127.0.0.1:<端口>}
     */
    public String uri() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * 收到的请求。
     *
     * @return 请求，按收到的先后
     */
    public List<ReceivedRequest> receivedRequests() {
        return receivedRequests;
    }

    /**
     * 收到的一个请求。
     *
     * @param method  请求方法
     * @param target  请求目标（路径加查询串）
     * @param headers 请求头（只读）
     * @param body    请求体原文
     */
    public record ReceivedRequest(String method, String target, HttpHeaders headers, byte[] body) {
    }

    /**
     * 清空记录，恢复缺省的响应头。
     */
    public void clear() {
        receivedRequests.clear();
        receivedPaths.clear();
        receivedAuthorizations.clear();
        responseHeaders = Map.of();
    }

    /**
     * 之后的响应都带上这些头。
     *
     * @param headers 响应头
     */
    public void respondWithHeaders(Map<String, List<String>> headers) {
        responseHeaders = Map.copyOf(headers);
    }

    /**
     * 收到的 {@code Authorization} 头。
     *
     * @return 头的值，按收到的先后
     */
    public List<String> receivedAuthorizations() {
        return receivedAuthorizations;
    }

    /**
     * 停止。
     */
    public void stop() {
        server.stop(0);
    }
}
