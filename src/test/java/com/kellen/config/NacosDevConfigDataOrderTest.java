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
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 用真实 Boot 默认搜索路径、操作系统环境和 Nacos 配置绑定验证引导配置的连接合同（维护者 2026-12-25 定）：什么都不给时，
 * 每个 profile 连到写在自己那份配置里的环境；进程环境变量压过 dev 私有文件，dev 私有文件压过缺省值；test、prod 不读 dev 私有文件。
 * 子进程读的是本仓真实的引导配置，远程 import 换成不联网的 probe；probe 协议不创建 Nacos 客户端或访问网络。
 */
class NacosDevConfigDataOrderTest {

    private static final String PRIVATE_ADDRESS = "private-dev.invalid:8848";
    private static final String PRIVATE_NAMESPACE = "probe-private";
    /** 服务器、容器与 Kubernetes 的给法：进程环境变量。 */
    private static final Map<String, String> PROCESS_ENVIRONMENT = Map.of(
            "GITHUB_NACOS_SERVER_ADDR", "process.invalid:8848", "GITHUB_NACOS_NAMESPACE", "probe-process");

    @TempDir
    Path temporaryDirectory;

    @Test
    void devPrivateFileIsVisibleBeforeNacosResolverBindsConnectionProperties() throws Exception {
        ProbeResult result = probe("dev", Map.of(), privateProperties());

        assertConnected(result, PRIVATE_ADDRESS, PRIVATE_NAMESPACE);
        assertThat(result.output()).contains("RESOLVER_GROUP=PROBE_GROUP", "RESOLVER_USERNAME_PRESENT=true",
                "RESOLVER_PASSWORD_PRESENT=true", "PRIVATE_DEV_FILE_PRESENT=true");
    }

    /** 文档里首选、本机实际在用的是 YAML 形式的私有文件：它的值要压过引导配置里的缺省值，单独钉住。 */
    @Test
    void devPrivateYamlFileIsVisibleBeforeNacosResolverBindsConnectionProperties() throws Exception {
        ProbeResult result = probe("dev", Map.of(), "application-dev.yml",
                privateProperties().replaceAll("(?m)^([^=\\n]+)=(.*)$", "$1: \"$2\""));

        assertConnected(result, PRIVATE_ADDRESS, PRIVATE_NAMESPACE);
        assertThat(result.output()).contains("RESOLVER_GROUP=PROBE_GROUP", "RESOLVER_USERNAME_PRESENT=true",
                "RESOLVER_PASSWORD_PRESENT=true", "PRIVATE_DEV_FILE_PRESENT=true");
    }

    @Test
    void operatingSystemEnvironmentOverridesPrivateDevProperties() throws Exception {
        ProbeResult result = probe("dev", PROCESS_ENVIRONMENT, privateProperties());

        assertConnected(result, "process.invalid:8848", "probe-process");
        assertThat(result.output()).doesNotContain(PRIVATE_ADDRESS, PRIVATE_NAMESPACE);
    }

    /** 旧变量名只指向开发环境：留着它们会让另一个环境的进程悄悄连回开发环境，所以一个都不再读。 */
    @Test
    void retiredDevSpecificVariablesAreNoLongerRead() throws Exception {
        ProbeResult result = probe("dev", Map.of("GITHUB_NACOS_DEV_SERVER_ADDR", "retired.invalid:8848",
                "GITHUB_NACOS_DEV_NAMESPACE", "probe-retired"), privateProperties());

        assertConnected(result, PRIVATE_ADDRESS, PRIVATE_NAMESPACE);
        assertThat(result.output()).doesNotContain("retired.invalid", "probe-retired");
    }

    @Test
    void additionalProfilesKeepTheDevPrivateFileAvailable() throws Exception {
        ProbeResult result = probe("dev,extra", Map.of(), privateProperties());

        assertConnected(result, PRIVATE_ADDRESS, PRIVATE_NAMESPACE);
        assertThat(result.output()).contains("ACTIVE_PROFILES=dev,extra");
    }

    /** test、prod 不读 dev 私有文件；部署给的进程环境变量压过写在配置里的缺省值。 */
    @Test
    void otherProfilesTakeOverridesFromTheProcessEnvironmentAndNeverReadTheDevPrivateFile() throws Exception {
        for (String profile : List.of("test", "prod")) {
            ProbeResult result = probe(profile, PROCESS_ENVIRONMENT, privateProperties());

            assertConnected(result, "process.invalid:8848", "probe-process");
            assertThat(result.output()).contains("PRIVATE_DEV_FILE_PRESENT=false")
                    .doesNotContain(PRIVATE_ADDRESS, PRIVATE_NAMESPACE, "RESOLVER_GROUP=PROBE_GROUP");
        }
    }

    @Test
    void explicitSpringProfileOverridesTheAppEnvDefault() throws Exception {
        Map<String, String> environment = new HashMap<>(PROCESS_ENVIRONMENT);
        environment.put("SPRING_PROFILES_ACTIVE", "test");
        ProbeResult result = probe("dev", environment, privateProperties());

        assertConnected(result, "process.invalid:8848", "probe-process");
        assertThat(result.output()).contains("ACTIVE_PROFILES=test", "PRIVATE_DEV_FILE_PRESENT=false");
    }

    /** 拉下代码、什么都不给就能连：每个 profile 连到写在自己那份引导配置里的环境，账号是该环境的应用账号。 */
    @Test
    void everyProfileDefaultsToItsOwnEnvironmentWhenNothingIsGiven() throws Exception {
        for (String profile : List.of("dev", "test", "prod")) {
            ProbeResult result = probeWithoutPrivateFile(profile, Map.of());

            assertConnected(result, bootstrapDefault(profile, "GITHUB_NACOS_SERVER_ADDR"), "github-" + profile);
            assertEveryLine(result, "RESOLVER_NAMESPACE=", "github-" + profile);
            assertEveryLine(result, "RESOLVER_USERNAME=", "github-" + profile + "-app");
            assertThat(result.output()).contains("RESOLVER_GROUP=DEFAULT_GROUP", "PRIVATE_DEV_FILE_PRESENT=false");
        }
    }

    /** 口令：dev、test 带缺省值；生产环境还没有建，prod 不带，没给时 Nacos 客户端只拿到没解析的占位符、登录不上。 */
    @Test
    void onlyTheProductionProfileLeavesThePasswordToTheDeployment() throws Exception {
        for (String profile : List.of("dev", "test")) {
            assertEveryLine(probeWithoutPrivateFile(profile, Map.of()), "RESOLVER_PASSWORD_RESOLVED=", "true");
        }
        assertEveryLine(probeWithoutPrivateFile("prod", Map.of()), "RESOLVER_PASSWORD_RESOLVED=", "false");
        assertEveryLine(probeWithoutPrivateFile("prod", Map.of("GITHUB_NACOS_PASSWORD", "probe-password")),
                "RESOLVER_PASSWORD_RESOLVED=", "true");
    }

    /** 只给一部分：给了的用给的，没给的仍是本 profile 自己的缺省值，不会落到别的环境。 */
    @Test
    void aPartialOverrideKeepsTheRestOfTheProfileDefaults() throws Exception {
        for (String profile : List.of("dev", "test", "prod")) {
            assertConnected(probeWithoutPrivateFile(profile, Map.of("GITHUB_NACOS_SERVER_ADDR", "process.invalid:8848")),
                    "process.invalid:8848", "github-" + profile);
            assertConnected(probeWithoutPrivateFile(profile, Map.of("GITHUB_NACOS_NAMESPACE", "probe-process")),
                    bootstrapDefault(profile, "GITHUB_NACOS_SERVER_ADDR"), "probe-process");
        }
    }

    /** 空串不算没给：不报错，也不回到缺省值，所以私有文件与部署环境里不能留空的键。 */
    @Test
    void anEmptyVariableIsUsedAsGivenInsteadOfTheDefault() throws Exception {
        ProbeResult result = probeWithoutPrivateFile("test", Map.of("GITHUB_NACOS_SERVER_ADDR", ""));

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertEveryLine(result, "FINAL_ADDRESS=", "");
        assertThat(result.output()).doesNotContain(bootstrapDefault("test", "GITHUB_NACOS_SERVER_ADDR"));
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

    /** 引导配置里某个连接变量的缺省值：从本仓真实的 profile 文件读出来比，测试里不抄地址。 */
    private String bootstrapDefault(String profile, String variable) throws Exception {
        String filename = "application-" + profile + ".yml";
        try (var input = getClass().getResourceAsStream("/" + filename)) {
            if (input == null) {
                throw new IllegalStateException("Missing application configuration: " + filename);
            }
            Matcher matcher = Pattern.compile("\\$\\{" + variable + ":([^}]+)}")
                    .matcher(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            assertThat(matcher.find()).as("%s 要给 %s 带缺省值", filename, variable).isTrue();
            return matcher.group(1);
        }
    }

    private ProbeResult probe(String appEnv, Map<String, String> environmentOverrides, String properties)
            throws Exception {
        return probe(appEnv, environmentOverrides, "application-dev.properties", properties);
    }

    /** 开发机以外的样子：工作目录里没有任何私有文件。 */
    private ProbeResult probeWithoutPrivateFile(String appEnv, Map<String, String> environmentOverrides)
            throws Exception {
        return probe(appEnv, environmentOverrides, null, null);
    }

    /** 每次使用独立 cwd 和真实进程环境，避免依赖或修改测试机的私有连接配置。privateFileName 为 null 时不放私有文件。 */
    private ProbeResult probe(String appEnv, Map<String, String> environmentOverrides, String privateFileName,
                              String privateFileContent) throws Exception {
        Path scenario = Files.createTempDirectory(temporaryDirectory, "scenario-");
        Path classpath = Files.createDirectories(scenario.resolve("classpath"));
        Path workingDirectory = Files.createDirectories(scenario.resolve("working"));
        copyApplicationConfiguration(classpath, "application.yml");
        for (String profile : List.of("dev", "test", "prod")) {
            copyApplicationConfiguration(classpath, "application-" + profile + ".yml");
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
        processBuilder.environment().put("APP_ENV", appEnv);
        processBuilder.environment().putAll(environmentOverrides);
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

    /** 使用本仓真实配置，只把远程 import 替换为不联网的可选 probe；不镜像连接占位符。 */
    private void copyApplicationConfiguration(Path directory, String filename) throws Exception {
        try (var input = getClass().getResourceAsStream("/" + filename)) {
            if (input == null) {
                throw new IllegalStateException("Missing application configuration: " + filename);
            }
            String configuration = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            configuration = configuration.replaceAll("(?<![\\w.-])(?:optional:)?nacos:(?=\\S)",
                    "optional:probe:");
            Files.writeString(directory.resolve(filename), configuration);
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

    private String privateProperties() {
        return "GITHUB_NACOS_SERVER_ADDR=" + PRIVATE_ADDRESS + "\nGITHUB_NACOS_NAMESPACE=" + PRIVATE_NAMESPACE + "\n"
                + otherConnectionProperties();
    }

    /** 不含地址与命名空间的其余连接属性。 */
    private String otherConnectionProperties() {
        return "GITHUB_NACOS_GROUP=PROBE_GROUP\n"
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
            System.out.println("PRIVATE_DEV_FILE_PRESENT=" + environment.containsProperty("GITHUB_NACOS_USERNAME"));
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

    /** 复用真实 Nacos 连接属性绑定；空远程资源列表保证本测试不访问外部服务。口令只报有没有、解析出来没有，不打印值。 */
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
            System.out.println("RESOLVER_USERNAME_PRESENT=" + !properties.getUsername().isEmpty());
            System.out.println("RESOLVER_PASSWORD_PRESENT=" + !properties.getPassword().isEmpty());
            System.out.println("RESOLVER_PASSWORD_RESOLVED=" + !properties.getPassword().contains("${"));
            return List.of();
        }
    }
}
