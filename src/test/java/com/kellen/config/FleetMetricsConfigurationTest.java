package com.kellen.config;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证原生 IDE 不生成 build-info 时仍能装配指标，且版本维度与显式启动版本一致。 */
class FleetMetricsConfigurationTest {
    /** 夹具环境名：部署时给的命名空间，不是任何真实环境。 */
    private static final String NAMESPACE = "fixture-env";


    @Test
    void nativeIdeContextStartsWithoutBuildProperties() {
        assertTags("1.1.1", null, NAMESPACE, "1.1.1");
    }

    @Test
    void explicitVersionTakesPriorityOverPackagedBuildProperties() {
        assertTags("1.1.1", "1.1.0", NAMESPACE, "1.1.1");
    }

    @Test
    void packagedBuildVersionIsUsedWhenNoExplicitVersionExists() {
        assertTags(null, "1.1.0", NAMESPACE, "1.1.0");
    }

    @Test
    void blankExplicitVersionFallsBackToPackagedBuildVersion() {
        assertTags("  ", "1.1.0", NAMESPACE, "1.1.0");
    }

    @Test
    void missingVersionsRemainExplicitlyUnknown() {
        assertTags(null, null, NAMESPACE, "unknown");
    }

    @Test
    void blankBuildVersionIsUnknownAndEnvironmentCanBeOverridden() {
        assertTags(null, "  ", "test", "unknown");
    }

    /** 没有任何环境名来源时记 unknown，不退回某个内置的环境名：标签错成别的环境比缺标签更难发现。 */
    @Test
    void environmentIsUnknownWhenNeitherTheOverrideNorTheNamespaceIsGiven() {
        assertThat(tags(new MockEnvironment(), null).getTag("environment")).isEqualTo("unknown");
    }

    /** 部署方漏给命名空间变量时占位符解析不了（服务此时也连不上配置中心），指标装配不因此抛错。 */
    @Test
    void anUnresolvedNamespacePlaceholderReadsAsUnknown() {
        MockEnvironment environment = new MockEnvironment().withProperty("custom.namespace", "${GITHUB_NACOS_NAMESPACE}");
        assertThat(tags(environment, null).getTag("environment")).isEqualTo("unknown");
    }

    private void assertTags(String explicitVersion, String buildVersion, String environmentName,
            String expectedVersion) {
        MockEnvironment environment = new MockEnvironment().withProperty("custom.namespace", NAMESPACE);
        if (explicitVersion != null) {
            environment.setProperty("spring.application.version", explicitVersion);
        }
        if (!NAMESPACE.equals(environmentName)) {
            environment.setProperty("observability.environment", environmentName);
        }
        Meter.Id id = tags(environment, buildVersion);
        assertThat(id.getTag("application")).isEqualTo("gateway");
        assertThat(id.getTag("version")).isEqualTo(expectedVersion);
        assertThat(id.getTag("environment")).isEqualTo(environmentName);
    }

    private static Meter.Id tags(MockEnvironment environment, String buildVersion) {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setEnvironment(environment);
            if (buildVersion != null) {
                Properties properties = new Properties();
                properties.setProperty("version", buildVersion);
                context.registerBean(BuildProperties.class, () -> new BuildProperties(properties));
            }
            context.register(FleetMetricsConfiguration.class);
            context.refresh();

            @SuppressWarnings("unchecked")
            MeterRegistryCustomizer<MeterRegistry> customizer = context.getBean(MeterRegistryCustomizer.class);
            customizer.customize(registry);
            return registry.counter("fleet.metrics.test").getId();
        } finally {
            registry.close();
        }
    }
}
