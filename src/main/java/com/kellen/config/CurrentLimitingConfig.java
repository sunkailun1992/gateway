package com.kellen.config;

import com.kellen.config.resilience.FailClosedRedisRateLimiter;
import com.kellen.config.resilience.GatewayErrorHandler;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.support.ConfigurationService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.StandardClaimNames;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.security.Principal;
import java.util.List;

/**
 * 网关限流（设计稿“限流”）：按登录用户计数的限流键，以及 Redis 出错时不放行的限流器。
 *
 * <p>限流键：浏览器会话（OIDC 登录）和 Bearer 访问令牌都取 Keycloak 的令牌主体 {@code sub}，同一个人用哪种方式都是同一个键
 * {@code user:<sub>}；没有登录信息时按客户端 IP，键是 {@code ip:<地址>}，取不到地址时是 {@code ip:unknown}，不会因为空键而放行。
 * 额度仍按路由分开算。算出的键放进请求属性 {@link GatewayErrorHandler#RATE_LIMIT_KEY}，触发限流时安全日志只记它的摘要。</p>
 *
 * <p>Nacos {@code gateway-spring.yaml} 的缺省过滤器用 {@code key-resolver: '#{@userKeyResolver}'} 引用这里的 Bean（1.5.0 起；
 * 之前的 {@code ipKeyResolver} 已删除，新旧模板不能混用）。</p>
 *
 * @author 孙凯伦
 */
@Configuration(proxyBeanMethods = false)
public class CurrentLimitingConfig {

    private static final String USER = "user:";

    private static final String IP = "ip:";

    private static final String UNKNOWN_ADDRESS = "unknown";

    /**
     * 按登录用户的限流键。
     *
     * @return 限流键解析器
     */
    @Bean
    public KeyResolver userKeyResolver() {
        return exchange -> exchange.getPrincipal()
                .flatMap(principal -> Mono.justOrEmpty(subject(principal)))
                .map(subject -> USER + subject)
                .switchIfEmpty(Mono.fromSupplier(() -> IP + clientAddress(exchange)))
                .doOnNext(key -> exchange.getAttributes().put(GatewayErrorHandler.RATE_LIMIT_KEY, key));
    }

    /**
     * Redis 出错时不放行的限流器，替换网关自动配置的同名 Bean（参数相同）。
     *
     * @param redisTemplate        Redis 客户端
     * @param script               令牌桶脚本
     * @param configurationService 按路由绑定限流参数
     * @return 限流器
     */
    @Bean
    public RedisRateLimiter redisRateLimiter(ReactiveStringRedisTemplate redisTemplate,
                                             @Qualifier(RedisRateLimiter.REDIS_SCRIPT_NAME) RedisScript<List<Long>> script,
                                             ConfigurationService configurationService) {
        return new FailClosedRedisRateLimiter(redisTemplate, script, configurationService);
    }

    /**
     * 令牌主体：Bearer 请求取访问令牌的 {@code sub}，浏览器会话取 OIDC 登录用户的 {@code sub}；匿名或其它认证方式没有。
     */
    private static String subject(Principal principal) {
        Object subject = null;
        if (principal instanceof JwtAuthenticationToken bearer) {
            subject = bearer.getToken().getSubject();
        } else if (principal instanceof OAuth2AuthenticationToken session) {
            subject = session.getPrincipal() instanceof OidcUser user ? user.getSubject()
                    : session.getPrincipal().getAttributes().get(StandardClaimNames.SUB);
        }
        return subject != null && StringUtils.hasText(subject.toString()) ? subject.toString() : null;
    }

    private static String clientAddress(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        return remote == null || remote.getAddress() == null ? UNKNOWN_ADDRESS : remote.getAddress().getHostAddress();
    }
}
