package com.kellen.config;

import com.alibaba.cloud.nacos.NacosConfigProperties;
import com.alibaba.cloud.nacos.configdata.NacosConfigDataLocationResolver;
import com.alibaba.cloud.nacos.configdata.NacosConfigDataResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.config.ConfigDataLocation;
import org.springframework.boot.context.config.ConfigDataLocationResolverContext;
import org.springframework.boot.context.config.Profiles;
import org.springframework.boot.logging.DeferredLogFactory;
import org.springframework.core.env.StandardEnvironment;

import java.io.File;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 用真实 Boot 默认搜索路径、操作系统环境和 Nacos 配置绑定验证引导配置的连接合同：只有一份 {@code application-prod.yml}
 * （维护者 2026-12-26 定），什么都不给就按写在里面的缺省值连（维护者 2026-12-25 定）；进程环境变量压过私有文件，私有文件压过缺省值；
 * 灰度实例（{@code prod,canary}）连的是同一套。子进程读的是本仓真实的引导配置，远程 import 换成不联网的 probe；
 * probe 协议不创建 Nacos 客户端或访问网络。
 */
class NacosConnectionConfigDataOrderTest {

    private static final String BOOTSTRAP = "application-prod.yml";

    private static final String PRIVATE_ADDRESS = "private.invalid:8848";

    private static final String PRIVATE_NAMESPACE = "probe-private";

    /** 服务器、容器与 Kubernetes 的给法：进程环境变量。 */
    private static final Map<String, String> PROCESS_ENVIRONMENT = Map.of(
            "GITHUB_NACOS_SERVER_ADDR", "process.invalid:8848", "GITHUB_NACOS_NAMESPACE", "probe-process");

    @TempDir
    Path temporaryDirectory;

    /** 拉下代码、什么都不给就能连：地址、命名空间、账号、口令都取引导配置里的缺省值，用不着任何私有文件。 */
    @Test
    void nothingGivenConnectsWithTheDefaultsInTheBootstrapFile() throws Exception {
        ProbeResult result = probe(Map.of(), null, null);

        assertConnected(result, bootstrapDefault("GITHUB_NACOS_SERVER_ADDR"), "github-dev");
        assertEveryLine(result, "RESOLVER_NAMESPACE=", "github-dev");
        assertEveryLine(result, "RESOLVER_USERNAME=", "github-dev-app");
        assertEveryLine(result, "RESOLVER_PASSWORD_RESOLVED=", "true");
        assertThat(result.output()).contains("ACTIVE_PROFILES=prod", "RESOLVER_GROUP=DEFAULT_GROUP", "PRIVATE_FILE_PRESENT=false");
    }

    /** 灰度实例只多激活一段，连接信息与正常实例一样。 */
    @Test
    void aCanaryInstanceConnectsLikeANormalOne() throws Exception {
        ProbeResult result = probe(Map.of("APP_ENV", "prod,canary"), null, null);

        assertConnected(result, bootstrapDefault("GITHUB_NACOS_SERVER_ADDR"), "github-dev");
        assertThat(result.output()).contains("ACTIVE_PROFILES=prod,canary");
    }

    @Test
    void thePrivateFileIsVisibleBeforeTheNacosResolverBindsConnectionProperties() throws Exception {
        assertPrivateFileWins(probe(Map.of(), "application-prod.properties", privateProperties()));
    }

    /** 文档里首选的是 YAML 形式的私有文件：它的值要压过引导配置里的缺省值，单独钉住。 */
    @Test
    void thePrivateYamlFileIsVisibleBeforeTheNacosResolverBindsConnectionProperties() throws Exception {
        assertPrivateFileWins(probe(Map.of(), BOOTSTRAP, privateProperties().replaceAll("(?m)^([^=\\n]+)=(.*)$", "$1: \"$2\"")));
    }

    @Test
    void operatingSystemEnvironmentOverridesThePrivateFile() throws Exception {
        ProbeResult result = probe(PROCESS_ENVIRONMENT, "application-prod.properties", privateProperties());

        assertConnected(result, "process.invalid:8848", "probe-process");
        assertThat(result.output()).doesNotContain(PRIVATE_ADDRESS, PRIVATE_NAMESPACE);
    }

    /** 旧变量名只指向开发环境：留着它们会让另一套环境的进程悄悄连回开发环境，所以一个都不再读。 */
    @Test
    void retiredDevSpecificVariablesAreNoLongerRead() throws Exception {
        ProbeResult result = probe(Map.of("GITHUB_NACOS_DEV_SERVER_ADDR", "retired.invalid:8848",
                "GITHUB_NACOS_DEV_NAMESPACE", "probe-retired"), null, null);

        assertConnected(result, bootstrapDefault("GITHUB_NACOS_SERVER_ADDR"), "github-dev");
        assertThat(result.output()).doesNotContain("retired.invalid", "probe-retired");
    }

    @Test
    void explicitSpringProfilesOverrideTheAppEnvDefault() throws Exception {
        ProbeResult result = probe(Map.of("APP_ENV", "prod", "SPRING_PROFILES_ACTIVE", "prod,canary"), null, null);

        assertConnected(result, bootstrapDefault("GITHUB_NACOS_SERVER_ADDR"), "github-dev");
        assertThat(result.output()).contains("ACTIVE_PROFILES=prod,canary");
    }

    /** 只给一部分：给了的用给的，没给的仍是缺省值。 */
    @Test
    void aPartialOverrideKeepsTheRestOfTheDefaults() throws Exception {
        assertConnected(probe(Map.of("GITHUB_NACOS_SERVER_ADDR", "process.invalid:8848"), null, null),
                "process.invalid:8848", "github-dev");
        assertConnected(probe(Map.of("GITHUB_NACOS_NAMESPACE", "probe-process"), null, null),
                bootstrapDefault("GITHUB_NACOS_SERVER_ADDR"), "probe-process");
    }

    /** 空串不算没给：不报错，也不回到缺省值，所以私有文件与部署环境里不能留空的键。 */
    @Test
    void anEmptyVariableIsUsedAsGivenInsteadOfTheDefault() throws Exception {
        ProbeResult result = probe(Map.of("GITHUB_NACOS_SERVER_ADDR", ""), null, null);

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertEveryLine(result, "FINAL_ADDRESS=", "");
        assertThat(result.output()).doesNotContain(bootstrapDefault("GITHUB_NACOS_SERVER_ADDR"));
    }

    private void assertPrivateFileWins(ProbeResult result) {
        assertConnected(result, PRIVATE_ADDRESS, PRIVATE_NAMESPACE);
        assertEveryLine(result, "RESOLVER_USERNAME=", "probe-user");
        assertThat(result.output()).contains("RESOLVER_GROUP=PROBE_GROUP", "PRIVATE_FILE_PRESENT=true");
    }

    private void assertConnected(ProbeResult result, String address, String namespace) {
        assertThat(result.exitCode()).as(result.output()).isZero();
        assertThat(result.output()).contains("RESOLVER_ADDRESS=" + address, "FINAL_ADDRESS=" + address,
                "RESOLVER_NAMESPACE=" + namespace, "FINAL_NAMESPACE=" + namespace, "CONFIGURATION_READY=true");
    }

    /** 以 prefix 开头的行至少有一行，并且每一行都正好是期望值：解析器被访问几次都不能出现别的值。 */
    private void assertEveryLine(ProbeResult result, String prefix, String expected) {
        assertThat(result.output().lines().filter(line -> line.startsWith(prefix)))
                .as(result.output())
                .isNotEmpty()
                .allMatch((prefix + expected)::equals);
    }

    /** 引导配置里某个连接变量的缺省值：从本仓真实的文件读出来比，测试里不抄地址。 */
    private String bootstrapDefault(String variable) throws Exception {
        Matcher matcher = Pattern.compile("\\$\\{" + variable + ":([^}]+)}").matcher(applicationConfiguration(BOOTSTRAP));
        assertThat(matcher.find()).as("%s 要给 %s 带缺省值", BOOTSTRAP, variable).isTrue();
        return matcher.group(1);
    }

    private String applicationConfiguration(String filename) throws Exception {
        try (var input = getClass().getResourceAsStream("/" + filename)) {
            if (input == null) {
                throw new IllegalStateException("Missing application configuration: " + filename);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 每次使用独立 cwd 和真实进程环境，避免依赖或修改测试机的私有连接配置。{@code privateFileName} 为 null 时工作目录里没有任何私有文件，
     * 也就是开发机以外的样子；{@code environment} 不含 {@code APP_ENV} 时用 {@code application.yml} 自己的缺省 profile。
     */
    private ProbeResult probe(Map<String, String> environment, String privateFileName, String privateFileContent) throws Exception {
        Path scenario = Files.createTempDirectory(temporaryDirectory, "scenario-");
        Path classpath = Files.createDirectories(scenario.resolve("classpath"));
        Path workingDirectory = Files.createDirectories(scenario.resolve("working"));
        for (String filename : List.of("application.yml", BOOTSTRAP)) {
            // 使用本仓真实配置，只把远程 import 替换为不联网的可选 probe；不镜像连接占位符。
            Files.writeString(classpath.resolve(filename),
                    applicationConfiguration(filename).replaceAll("(?<![\\w.-])(?:optional:)?nacos:(?=\\S)", "optional:probe:"));
        }
        if (privateFileName != null) {
            Path configDirectory = Files.createDirectories(workingDirectory.resolve("config"));
            Files.writeString(configDirectory.resolve(privateFileName), privateFileContent);
        }
        Path output = scenario.resolve("output.log");
        ProcessBuilder processBuilder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", childClasspath(classpath), ProbeMain.class.getName())
                .directory(workingDirectory.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
        processBuilder.environment().clear();
        processBuilder.environment().putAll(environment);
        Process process = processBuilder.start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).as("ConfigData 子进程必须及时结束").isTrue();
            return new ProbeResult(process.exitValue(), Files.readString(output));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    /** Gradle 的测试依赖在独立 classloader 中，不能只传 worker 的 java.class.path。 */
    private String childClasspath(Path fixtureClasspath) throws Exception {
        LinkedHashSet<String> entries = new LinkedHashSet<>();
        entries.add(fixtureClasspath.toString());
        for (ClassLoader loader = getClass().getClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) {
                for (java.net.URL url : urls.getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        entries.add(Path.of(url.toURI()).toAbsolutePath().toString());
                    }
                }
            }
        }
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            entries.add(Path.of(entry).toAbsolutePath().toString());
        }
        return String.join(File.pathSeparator, entries);
    }

    private static String privateProperties() {
        return "GITHUB_NACOS_SERVER_ADDR=" + PRIVATE_ADDRESS + "\nGITHUB_NACOS_NAMESPACE=" + PRIVATE_NAMESPACE + "\n"
                + "GITHUB_NACOS_GROUP=PROBE_GROUP\n"
                + "GITHUB_NACOS_USERNAME=probe-user\n"
                + "GITHUB_NACOS_PASSWORD=probe-password\n";
    }

    private record ProbeResult(int exitCode, String output) {
    }

    /** 只执行 ConfigData 阶段，不创建 ApplicationContext、Nacos 客户端或 Web 服务。 */
    public static class ProbeMain {
        public static void main(String[] args) {
            StandardEnvironment environment = new StandardEnvironment();
            ConfigDataEnvironmentPostProcessor.applyTo(environment, null, null, List.of());
            assertResolverVisited();
            System.out.println("ACTIVE_PROFILES=" + String.join(",", environment.getActiveProfiles()));
            System.out.println("PRIVATE_FILE_PRESENT=" + environment.containsProperty("GITHUB_NACOS_USERNAME"));
            System.out.println("FINAL_ADDRESS=" + environment.getRequiredProperty("custom.nacos-ip"));
            System.out.println("FINAL_NAMESPACE=" + environment.getRequiredProperty("custom.namespace"));
            System.out.println("CONFIGURATION_READY=true");
        }

        private static void assertResolverVisited() {
            if (!ProbeResolver.visited) {
                throw new IllegalStateException("Nacos ConfigData resolver probe was not visited");
            }
        }
    }

    /** 复用真实 Nacos 连接属性绑定；空远程资源列表保证本测试不访问外部服务。口令只报解析出来没有，不打印值。 */
    public static class ProbeResolver extends NacosConfigDataLocationResolver {
        private static boolean visited;

        public ProbeResolver(DeferredLogFactory logs) {
            super(logs);
        }

        @Override
        protected String getPrefix() {
            return "probe:";
        }

        @Override
        public List<NacosConfigDataResource> resolveProfileSpecific(ConfigDataLocationResolverContext context,
                ConfigDataLocation location, Profiles profiles) {
            NacosConfigProperties properties = loadProperties(context);
            visited = true;
            System.out.println("RESOLVER_ADDRESS=" + properties.getServerAddr());
            System.out.println("RESOLVER_NAMESPACE=" + properties.getNamespace());
            System.out.println("RESOLVER_GROUP=" + properties.getGroup());
            System.out.println("RESOLVER_USERNAME=" + properties.getUsername());
            System.out.println("RESOLVER_PASSWORD_RESOLVED="
                    + (!properties.getPassword().isEmpty() && !properties.getPassword().contains("${")));
            return List.of();
        }
    }
}
