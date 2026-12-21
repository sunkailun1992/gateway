package com.kellen.config.security;

import org.springframework.security.oauth2.client.oidc.authentication.ReactiveOidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoderFactory;
import org.springframework.util.Assert;

import java.time.Duration;

/**
 * 登录回调校验 ID 令牌用的解码器工厂：Spring Security 缺省的工厂（{@link ReactiveOidcIdTokenDecoderFactory}：只收 RS256，按 OIDC Core
 * 3.1.3.7 校验签发方、受众、有效期等，按客户端注册缓存解码器与公钥集）外面套 {@link FailClosedReactiveJwtDecoder}，取公钥整体限时
 * （设计稿“取 Keycloak 元数据和公钥，整体 5 秒”）。
 *
 * <p>缺省工厂取公钥用的 WebClient 没有响应超时，也没有换 WebClient 的入口，Keycloak 卡住时登录回调会一直挂着。套上限时后到点抛
 * {@code JwtException}，登录的认证管理器按 {@code invalid_id_token} 判登录失败、跳登录失败页；失败不缓存，Keycloak 恢复后照常登录。
 * {@code oauth2Login} 按类型 {@code ReactiveJwtDecoderFactory<ClientRegistration>} 取容器里的这个 Bean。</p>
 *
 * @author 孙凯伦
 */
final class TimedOidcIdTokenDecoderFactory implements ReactiveJwtDecoderFactory<ClientRegistration> {

    private final ReactiveOidcIdTokenDecoderFactory defaults = new ReactiveOidcIdTokenDecoderFactory();

    private final Duration limit;

    /**
     * 创建工厂。
     *
     * @param limit 一次校验（含取公钥）最多等多久
     */
    TimedOidcIdTokenDecoderFactory(Duration limit) {
        Assert.isTrue(limit != null && limit.isPositive(), "limit must be positive");
        this.limit = limit;
    }

    @Override
    public ReactiveJwtDecoder createDecoder(ClientRegistration registration) {
        return new FailClosedReactiveJwtDecoder(defaults.createDecoder(registration), limit, "登录回调校验 ID 令牌");
    }
}
