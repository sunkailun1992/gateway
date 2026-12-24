package com.kellen.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

/** 为进程指标增加固定部署维度；业务会话、患者、租户与 trace ID 不能作为指标标签。 */
@Configuration(proxyBeanMethods = false)
public class FleetMetricsConfiguration {
    @Bean
    MeterRegistryCustomizer<MeterRegistry> fleetMetricsTags(ObjectProvider<BuildProperties> buildProperties,
            Environment environment) {
        String version = environment.getProperty("spring.application.version");
        if (!StringUtils.hasText(version)) {
            BuildProperties build = buildProperties.getIfAvailable();
            version = build == null ? null : build.getVersion();
        }
        // 原生 IDE 没有 build-info；显式启动版本与 OTel 对齐，缺失时不伪造构建版本。
        String metricsVersion = StringUtils.hasText(version) ? version : "unknown";
        return registry -> registry.config().commonTags("application", "gateway", "version", metricsVersion,
                "environment", environmentName(environment));
    }

    /**
     * 环境名不写死在代码里：显式的 {@code observability.environment} 优先，否则取本服务连的命名空间（{@code custom.namespace}，
     * 部署时给），两者都没有记 {@code unknown}。
     */
    private static String environmentName(Environment environment) {
        String explicit = environment.getProperty("observability.environment");
        if (StringUtils.hasText(explicit)) {
            return explicit;
        }
        try {
            String namespace = environment.getProperty("custom.namespace");
            return StringUtils.hasText(namespace) ? namespace : "unknown";
        } catch (IllegalArgumentException unresolvedPlaceholder) {
            // 命名空间变量没给时占位符解析不了；服务此时连不上配置中心，这里不再多抛一个错。
            return "unknown";
        }
    }
}
