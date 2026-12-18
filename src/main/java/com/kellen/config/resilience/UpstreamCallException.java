package com.kellen.config.resilience;

import java.util.Objects;

/**
 * 转发到上游失败，已按设计稿“出错时回什么”归好类，由 {@link GatewayErrorHandler} 统一回 JSON。熔断关着（{@code off}）时也照样归类。
 *
 * <p>原来的异常作为原因保留；这一层只是类别，不带自己的堆栈。</p>
 *
 * @author 孙凯伦
 */
public final class UpstreamCallException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * 失败的类别。
     */
    public enum Kind {

        /** 连不上：连接被拒、连接超时、解析不了主机名。请求没有发出，回 503。 */
        UNREACHABLE,

        /** 请求发出后连接断开，回 502；不带 {@code Retry-After}，免得客户端重发写请求。 */
        DISCONNECTED,

        /** 等响应头超时，回 504。 */
        TIMEOUT,

        /** 上游证书不受信任，或握手时收到对方的 TLS 告警：回 502，不计入熔断。 */
        UNTRUSTED
    }

    /** 失败的类别。 */
    private final Kind kind;

    /**
     * @param kind  失败的类别
     * @param cause 原来的异常
     */
    public UpstreamCallException(Kind kind, Throwable cause) {
        super("转发到上游失败：" + Objects.requireNonNull(kind, "kind"), cause, false, false);
        this.kind = kind;
    }

    /**
     * @return 失败的类别
     */
    public Kind kind() {
        return kind;
    }
}
