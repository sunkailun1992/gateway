package com.kellen.config;

import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.StandardClaimNames;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.util.StringUtils;

import java.security.Principal;
import java.util.Map;

/**
 * 这次请求的登录用户，限流按它计数、灰度按它选人：浏览器会话（OIDC 登录）与 Bearer 访问令牌取同样两个 Keycloak 声明，
 * 同一个人用哪种方式进来都一样。令牌在到这里之前已由 Spring Security 校验过。
 *
 * @param subject   令牌主体 {@code sub}；没登录、认不出或是空白时为 null
 * @param loginName 登录名 {@code preferred_username}；没登录、认不出或是空白时为 null
 */
record SignedInUser(String subject, String loginName) {

    /**
     * 从认证结果里取。
     *
     * @param principal 认证结果
     * @return 登录用户；匿名或其它认证方式两项都是 null
     */
    static SignedInUser of(Principal principal) {
        if (principal instanceof JwtAuthenticationToken bearer) {
            return of(bearer.getToken().getClaims());
        }
        if (principal instanceof OAuth2AuthenticationToken session) {
            // OIDC 登录用户的属性就是 ID 令牌与用户信息合并后的声明。
            return of(session.getPrincipal().getAttributes());
        }
        return new SignedInUser(null, null);
    }

    private static SignedInUser of(Map<String, Object> claims) {
        return new SignedInUser(text(claims.get(StandardClaimNames.SUB)), text(claims.get(StandardClaimNames.PREFERRED_USERNAME)));
    }

    private static String text(Object value) {
        return value != null && StringUtils.hasText(value.toString()) ? value.toString() : null;
    }
}
