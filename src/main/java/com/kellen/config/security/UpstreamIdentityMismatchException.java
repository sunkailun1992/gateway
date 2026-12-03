package com.kellen.config.security;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 上游实例出示的身份不是这条路由的目标服务：请求没有发出，网关回 502。
 */
public class UpstreamIdentityMismatchException extends ResponseStatusException {

    /**
     * @param reason 原因（期望与实际的身份，不含证书内容）
     */
    public UpstreamIdentityMismatchException(String reason) {
        super(HttpStatus.BAD_GATEWAY, reason);
    }
}
