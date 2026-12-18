package com.kellen.config.resilience;

/**
 * 限流用的 Redis 出错或超时，这次请求不能放行，由 {@link GatewayErrorHandler} 回 503（C0230）。
 *
 * <p>网关自带的限流器在 Redis 出错时会放行并把剩余额度写成 −1，具体原因由它自己记日志；这里只表示“没能判断是否超额”，不带堆栈。</p>
 *
 * @author 孙凯伦
 */
public final class RateLimiterUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * 限流器没能从 Redis 得到结果。
     */
    public RateLimiterUnavailableException() {
        super("限流用的 Redis 暂时不可用", null, false, false);
    }
}
