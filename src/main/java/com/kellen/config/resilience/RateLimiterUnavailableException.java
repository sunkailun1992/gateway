package com.kellen.config.resilience;

/**
 * 限流用的 Redis 出错或超时，这次请求不能放行，由 {@link GatewayErrorHandler} 回 503（C0230）。
 *
 * <p>网关自带的限流器在 Redis 出错时会放行并把剩余额度写成 −1；这里表示“没能判断是否超额”。它自己记的那条出错日志带堆栈，
 * 堆栈里有 Redis 的地址，线上在 Nacos 的 {@code logging.yml} 里关掉了，所以这里带上最里层异常的类名（{@link #causeType()}），
 * 由 {@link GatewayErrorHandler} 记在回 503 的那行日志里。只带类名：不带异常消息、不挂原因、不带堆栈。</p>
 *
 * @author 孙凯伦
 */
public final class RateLimiterUnavailableException extends RuntimeException {

    /** 限流器没记下出错原因时的写法。 */
    public static final String UNKNOWN_CAUSE = "未知";

    private static final long serialVersionUID = 1L;

    private final String causeType;

    /**
     * 限流器没能从 Redis 得到结果，也没记下原因。
     */
    public RateLimiterUnavailableException() {
        this(UNKNOWN_CAUSE);
    }

    /**
     * 限流器没能从 Redis 得到结果。
     *
     * @param causeType 最里层异常的类名；没有或空白时记作 {@value #UNKNOWN_CAUSE}
     */
    public RateLimiterUnavailableException(String causeType) {
        super("限流用的 Redis 暂时不可用", null, false, false);
        this.causeType = causeType == null || causeType.isBlank() ? UNKNOWN_CAUSE : causeType;
    }

    /**
     * @return 最里层异常的类名，没记下时是 {@value #UNKNOWN_CAUSE}
     */
    public String causeType() {
        return causeType;
    }
}
