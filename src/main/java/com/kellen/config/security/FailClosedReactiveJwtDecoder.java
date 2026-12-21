package com.kellen.config.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.util.Assert;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * 签发方元数据或公钥集暂时取不到时，按「无法校验令牌」拒绝 Bearer 请求（401 JSON），与 utils servlet 侧的 FailClosedJwtDecoder 一致。
 *
 * <p>Spring Boot 按 issuer-uri 建的响应式解码器延迟发现签发方：发现失败抛的不是 {@link JwtException}；公钥集取不到时还可能
 * 什么都不返回，{@code AuthenticationWebFilter} 随即抛 {@code IllegalStateException("No provider found…")}。两种都会以 500 和
 * 堆栈结束。这里统一换成 {@link JwtException}，由标准的 JWT 认证管理器转成认证服务异常、交给 401 入口；只记一行警告，
 * 失败不缓存，签发方恢复后下一个请求照常校验。</p>
 *
 * <p>整个校验限时（设计稿“取 Keycloak 元数据和公钥，整体 5 秒”）：第一次校验要先取元数据再取公钥，每次请求各有自己的响应超时，
 * 加起来会超过 5 秒；这里给整个 {@code decode} 套一个总限时，到点同样按取不到处理（401）。公钥已缓存时校验在本地完成，碰不到这个限时。</p>
 *
 * <p>登录回调校验 ID 令牌也套这一层（{@link TimedOidcIdTokenDecoderFactory}）：Spring Security 缺省的 ID 令牌解码器取公钥没有超时，
 * 到点抛 {@link JwtException}，由登录的认证管理器按 {@code invalid_id_token} 判登录失败。</p>
 *
 * @author 孙凯伦
 */
final class FailClosedReactiveJwtDecoder implements ReactiveJwtDecoder {

    private static final Logger log = LoggerFactory.getLogger(FailClosedReactiveJwtDecoder.class);

    private final ReactiveJwtDecoder delegate;

    private final Duration limit;

    private final String purpose;

    /**
     * 包装解码器。
     *
     * @param delegate 原来的解码器（Spring Boot 按 issuer-uri 建的，或 Spring Security 缺省的 ID 令牌解码器）
     * @param limit    一次校验（含取元数据和公钥）最多等多久
     * @param purpose  日志里说明在校验什么，如 {@code 校验 Bearer 令牌}
     */
    FailClosedReactiveJwtDecoder(ReactiveJwtDecoder delegate, Duration limit, String purpose) {
        Assert.notNull(delegate, "delegate cannot be null");
        Assert.isTrue(limit != null && limit.isPositive(), "limit must be positive");
        Assert.hasText(purpose, "purpose cannot be empty");
        this.delegate = delegate;
        this.limit = limit;
        this.purpose = purpose;
    }

    @Override
    public Mono<Jwt> decode(String token) {
        return Mono.defer(() -> delegate.decode(token))
                .timeout(limit, Mono.defer(() -> {
                    log.warn("{}时取签发方元数据或公钥超过 {} 毫秒", purpose, limit.toMillis());
                    return Mono.error(new JwtException("签发方元数据或公钥暂时取不到"));
                }))
                .onErrorMap(failure -> !(failure instanceof JwtException), failure -> {
                    log.warn("{}时取不到签发方元数据或公钥：{}", purpose, rootType(failure));
                    return new JwtException("签发方元数据或公钥暂时取不到", failure);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("{}时公钥集没有返回结果", purpose);
                    return Mono.error(new JwtException("签发方公钥暂时取不到"));
                }));
    }

    /** 最里层原因的类名，不带消息：连不上、超时等异常的消息里带着 Keycloak 的地址，日志里不许有内部地址。 */
    private static String rootType(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getClass().getSimpleName();
    }
}
