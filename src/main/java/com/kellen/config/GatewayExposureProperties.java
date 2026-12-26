package com.kellen.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 网关公网暴露面配置。
 *
 * <p>只控制 Swagger UI / OpenAPI 文档能否经网关访问；Actuator 拦截是固定规则，不提供开关。
 * 开发机由 kellen-workspace 的启动器给环境变量 {@code GATEWAY_EXPOSURE_API_DOCS_ENABLED=true}；服务器上要临时打开时写在 Nacos
 * {@code gateway-spring.yaml}，推送后不用重启。</p>
 */
@Component
@ConfigurationProperties(prefix = "gateway.exposure")
public class GatewayExposureProperties {

    /**
     * 是否允许经网关访问 Swagger UI 与 OpenAPI 文档（含 {@code /{service}/v3/api-docs} 转发）。
     *
     * <p>不配置或留空都是关。</p>
     */
    private Boolean apiDocsEnabled;

    public Boolean getApiDocsEnabled() {
        return apiDocsEnabled;
    }

    public void setApiDocsEnabled(Boolean apiDocsEnabled) {
        this.apiDocsEnabled = apiDocsEnabled;
    }
}
