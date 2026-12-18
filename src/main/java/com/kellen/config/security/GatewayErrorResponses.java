package com.kellen.config.security;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 网关出错时的统一 JSON：字段与各服务的统一响应（ApiResponse）一致，便于 admin-web 用同一套逻辑处理。不回显令牌或异常细节。
 * 安全错误与转发出错（{@code GatewayErrorHandler}）都用它生成。
 *
 * @author 孙凯伦
 */
public final class GatewayErrorResponses {

    private GatewayErrorResponses() {
    }

    /**
     * 写错误响应。
     *
     * @param exchange 当前请求
     * @param status   HTTP 状态
     * @param code     统一错误码（与 utils ReturnCode 一致，如 A0220、A0301）
     * @param message  稳定的错误提示（不含请求数据）
     * @return 写完成
     */
    static Mono<Void> write(ServerWebExchange exchange, HttpStatus status, String code, String message) {
        return write(exchange, status, code, message, null);
    }

    /**
     * 写错误响应，可带 {@code Retry-After}。429 与 503 一律带 {@code Cache-Control: no-store}：这类回答只说明此刻忙或不可用，
     * 不能被浏览器或中间代理缓存（RFC 9111 §5.2.2.5）。
     *
     * @param exchange   当前请求
     * @param status     HTTP 状态
     * @param code       统一错误码（与 utils ReturnCode 一致，如 A0501、C0230）
     * @param message    稳定的错误提示（不含请求数据）
     * @param retryAfter 建议多久以后再试，按秒向上取整、至少 1 秒写进 {@code Retry-After}（RFC 9110 §10.2.3）；空表示不带
     * @return 写完成
     */
    public static Mono<Void> write(ServerWebExchange exchange, HttpStatus status, String code, String message, Duration retryAfter) {
        ServerHttpResponse response = exchange.getResponse();
        if (retryAfter != null) {
            response.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(seconds(retryAfter)));
        }
        if (status == HttpStatus.TOO_MANY_REQUESTS || status == HttpStatus.SERVICE_UNAVAILABLE) {
            response.getHeaders().setCacheControl(CacheControl.noStore());
        }
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        String body = "{\"success\":false,\"code\":\"" + code + "\",\"data\":null,\"errorMessage\":\"" + message + "\"}";
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    /** 按秒向上取整，至少 1 秒：0 秒会让客户端立刻重发。 */
    private static long seconds(Duration retryAfter) {
        long seconds = retryAfter.getSeconds() + (retryAfter.getNano() > 0 ? 1 : 0);
        return Math.max(1, seconds);
    }
}
