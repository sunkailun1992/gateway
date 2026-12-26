# gateway

`gateway` 是基于 Spring Cloud Gateway 的入口网关服务，面向 Java 21 / Spring Boot 4 / Spring Cloud 2025.1.x。承担路由转发、跨域预检、网关限流与 Nacos 配置加载；第5阶段起也是 BFF：浏览器经 Keycloak 登录、会话存 Redis，转发时把会话里的访问令牌换成 Bearer 头。

## 当前定位

- 服务名：`gateway`
- 默认端口：`7100`
- Java 版本：`21`
- Spring Boot：`4.1.3`
- Spring Cloud：`2025.1.5`
- Spring Cloud Alibaba：`2025.1.0.0`
- Nacos Client：`3.3.0`
- Gradle Wrapper：`9.9.1`
- 配置中心：Nacos SDK `<NACOS_SDK_ADDR>`，当前应用端口 `8848`；控制台端口 `18080`
- Nacos namespace ID：`github-dev`

## 服务边界

- 从 Nacos 读取远程网关路由配置。
- 通过 Nacos Discovery 发现后端服务。
- 使用 `lb://service-name` 转发到后端服务。
- 处理浏览器跨域预检请求。
- 使用 `RequestRateLimiter` 做网关级限流：按登录用户计数，没有登录信息时按来源 IP；限流用的 Redis 出错时回 503，不放行。
- 按上游服务与泳道熔断，转发有连接与等响应头超时，出错统一回 JSON（1.5.0 起，见「服务间熔断与限流」）。
- 按名单和比例把登录用户的请求分给灰度实例（1.7.0 起，见「只有一份环境配置、按名单和比例选灰度」）。
- 从 Nacos 远程 `logging.yml` 读取日志配置。
- BFF：浏览器经 Keycloak（`github-dev` 域，授权码加 PKCE）登录，会话存 Spring Session（Redis）；转发时 `TokenRelay` 把会话里的访问令牌换成 `Authorization: Bearer`，并去掉 `Cookie` 头，访问令牌到期用刷新令牌续期。
- 脚本与工具直接带 Bearer 访问令牌：网关校验签发方、受众（`github-api`、`github-mcp`，以及 ai 经令牌交换调 ai-agent 用的 `github-ai-agent`：AgentCard 登记的调用地址是网关）、有效期与 RS256 后原样转发；各服务仍只认自己的受众。
- 只拒绝未认证的请求（页面跳转去登录，API 与 XHR 返回 401 JSON）；细粒度授权、租户与数据权限仍在各服务。

## 禁止事项

- 网关不做业务权限、租户或数据范围判断，也不解析业务上下文；认证只用 Spring Security 的标准 OAuth2 组件（登录、资源服务器、TokenRelay）。独立管理监听端口仅为 Prometheus 执行运维令牌校验。
- 不恢复旧 `TokenFilter`、`UserRpc`、`RedisUtils` token 鉴权。
- 不解析、组装或判断业务 `ApiResponse`。
- 不查询 Redis 用户对象或接口权限列表；登录态只存在 Spring Session 的会话里（含 Keycloak 的访问令牌与刷新令牌），不另建令牌存储。
- 不调用 `user/authUserSystem` 做二次鉴权。
- 不恢复 Ribbon 负载均衡规则。
- 不保留本地 `docs/nacos/gateway-spring.yaml`。
- 不保留本地 `src/main/resources/logback-spring.xml`。
- 不接入 SLS、Loghub 或阿里云日志 appender。
- 不复制同级 `../utils` 的工具类源码到本项目。
- 不恢复自写 `/swagger-resources` 聚合 Controller；OpenAPI UI 聚合只使用 Springdoc 官方 Swagger UI，并由 Nacos 配置服务列表。

## 当前路由

网关在路由前固定拦截自身及后端转发路径中的 Actuator 管理端点，返回 404；只保留根路径 `/actuator/health` 与 liveness/readiness 探针。这一层只按路径拦截，登录与令牌由安全链处理，业务鉴权仍由后端负责。独立管理端口只允许探活和带有效 `actuatorReq` 的 Prometheus GET，其余管理入口固定 404，详见 [监控采集与回滚](docs/fleet-observability.md)。Swagger UI / OpenAPI 默认关闭，`gateway.exposure.api-docs-enabled` 显式设成 `true` 才开（1.7.0 起）：开发机由 kellen-workspace 的启动器用环境变量给，服务器上要临时打开时写在个人 Nacos。此过滤不替代来源白名单、CORS 或后端授权。

当前远程 Nacos `gateway-spring.yaml`（模板在 `../utils/ops/nacos/DEFAULT_GROUP/gateway-spring.yaml`）的默认过滤器与路由：

```text
default-filters（按顺序作用于全部路由）：
  RequestRateLimiter            Redis 令牌桶限流（按登录用户计数，没登录按来源 IP；Redis 出错回 503）
  TokenRelay                    会话请求：把会话里的访问令牌换成 Bearer 头（Bearer 请求原样）
  RemoveRequestHeader=Cookie    网关会话 Cookie 不进下游
routes（按 order 匹配，专属路径在 /api/** 兜底前）：
  /auth/**                                         → user
  /user/**                                         → user（StripPrefix=1，文档等兼容前缀）
  /message/**                                      → message（StripPrefix=1）
  /report/**                                       → report（StripPrefix=1）
  /api/mcp/**、/.well-known/oauth-protected-resource/** → mcp
  /api/agents/**                                   → ai-agent
  /api/ai-memory/**                                → ai-memory
  POST /api/ai/chat                                → ai（长接口，等响应头 60 秒）
  POST /api/rag/documents                          → rag（长接口，590 秒）
  POST /api/rag/documents/*/validation             → rag（长接口，110 秒）
  POST /api/rag/graphs/sync                        → rag（长接口，290 秒）
  /api/rag/**                                      → rag
  /api/**                                          → ai
```

`/oauth2/**`（登录入口）、`/login/oauth2/code/**`（Keycloak 回调）与 `/logout` 由网关自己处理，不转发；user 的旧登录、OAuth 与发现接口已在第5阶段删除。

## OpenAPI 文档

网关内置 Springdoc 官方 Swagger UI，聚合入口：

```text
http://网关地址/swagger-ui/index.html
```

聚合服务列表放在 Nacos 远程 `gateway-spring.yaml` 的 `springdoc.swagger-ui.urls`，后端服务仍保留标准 OpenAPI3 原始文档，网关负责把服务路径转发到对应服务：

```text
http://网关地址/user/v3/api-docs
http://网关地址/message/v3/api-docs
http://网关地址/report/v3/api-docs
```

新增微服务时，在 Nacos 远程 `gateway-spring.yaml` 同步增加业务路由和 `springdoc.swagger-ui.urls` 条目，不再维护本地聚合配置。

## 内部 HTTP mTLS（1.4.0 起）

服务身份第二期：网关引入 `com:fleet-identity`（不依赖 utils 与 Servlet），模式跟随 Nacos `FLEET_SECURITY/fleet-security-policy.yaml` 的 `fleet.security.http.mode`（非 optional 导入：连不上配置中心时启动失败）。

- 主端口 7100 是浏览器入口，保持明文（`fleet.security.http.server-tls: false`）。
- 转发到各服务：HTTP 启动模式不是 off 时，转发用的 HttpClient 出示网关证书（`spiffe://github-dev/gateway`，进程内续期），按路由本身 `lb://<服务>` 的稳定服务名核对上游证书身份（灰度实例也出示稳定身份）；不符或不是 TLS 时请求不发出、回 502，记 `fleet.http.identity.decisions{side=client, reason=server_mismatch}`。
- 独立管理端口 17100 改 HTTPS（网关证书，客户端证书可选），按管理路由只许 `prometheus`、`dev-tools`：strict 下其他身份或没证书回 403，permissive 只记“本该拒绝”；`actuatorReq` 运维令牌照旧。
- 网关的身份文件与 AppRole 凭据在私有目录，三个环境变量见 `kellen-workspace/docs/service-environment.md`。

## 事务令牌头（1.4.1 起）

服务身份第三期：网关在路由匹配前删掉所有入站请求的 `Txn-Token` 头（`TrafficGovernanceHeaderFilter`；不分大小写、不分路由，也不看流量治理开关与灰度授权）。事务令牌只由服务向令牌服务申请、在服务之间传递，客户端带进来的一律不转发；浏览器与工具照旧带访问令牌。`com:fleet-identity` 升到 1.0.3，CI 固定到 utils 发布提交 a1acfe7。

## Spring Boot 4.1（1.4.2 起）

升 Spring Boot 4.1.3、Spring Cloud 2025.1.5（4.0.x 的免费支持 2026-12-31 结束），`com:fleet-identity` 升到 1.1.0（只为发布 POM 换基线，class 与 1.0.3 相同），CI 固定到 utils 2.3.0 的发布提交。本服务代码不变。回滚：退回 1.4.1（Boot 4.0.9、fleet-identity 1.0.3）。

## 服务间熔断与限流（1.5.0 起）

服务韧性设计稿（kellen-workspace `docs/superpowers/specs/2026-12-15-service-resilience-design.md`「网关」一节）的网关部分。新依赖 `com:fleet-resilience:1.0.0`（熔断，与各服务共用一套配置和开关），`com:fleet-identity` 升到 1.2.0，CI 固定到 utils 2.5.0 的发布提交。细则见 `docs/ai-coding/GATEWAY_CODING_SPEC.md`「超时、熔断与出错响应」，新增的键见 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`。

- **新版要配新的 `gateway-spring.yaml`**：旧模板里的限流键 `ipKeyResolver` 已经没有了，换成 `userKeyResolver`；旧版网关也认不得新模板。上线时先停网关，发布新模板，再启动；回滚时网关版本与模板两样一起退（停网关，恢复上一版 `gateway-spring.yaml` 与 1.4.2，再启动）。
- 熔断：`GatewayBreakerFilter` 在选实例之后、转发之前，按上游服务与灰度泳道熔断，档位与阈值来自 Nacos `traffic-governance.yaml`（`fleet.resilience.*`，推送后不用重启）。只计连不上、断开、等响应头超时；上游回的 5xx 原样交给客户端。四条长接口（对话、上传、校验、图谱同步）不计入统计、不当试探，只在熔断打开时跟着快速失败。
- 超时（模板）：连接 2 秒，等响应头缺省 9 秒（页面等 10 秒），长接口在各自路由的元数据里另设。
- 限流：按登录用户计数（会话与 Bearer 都取令牌主体），没有登录信息时按来源 IP；额度仍按路由分开算。Redis 出错或超时回 503，不放行；触发限流写 `[SECURITY]` 日志，只记限流键的摘要。
- 出错统一回 JSON：429 `A0501`、Redis 不可用 503 `C0230`、熔断打开 503 `B0220`、没有实例或连不上 503 `C0001`、断开 502 `C0001`、超时 504 `B0100`；429 与 503 带 `Retry-After` 与 `Cache-Control: no-store`。Redis 不可用按来源计数 `fleet.gateway.redis.unavailable{source=rate_limiter|session}`，告警 `FleetGatewayRedisUnavailable` 依赖它。
- Keycloak：登录注册的发现、Bearer 校验（发现加取公钥）、登录回调校验 ID 令牌（取公钥）各自整体 5 秒，Bearer 校验取公钥另有连接 2 秒、响应 5 秒；超时按“取不到”处理，登录入口回 503，带令牌的请求回 401，登录回调跳登录失败页。
- 测试：第一套容器测试 `GatewayRedisIT`（真实 Redis，中间隔着 Toxiproxy：超限、两个用户各自的额度、卡住、断开、读不出会话、恢复），只在 CI 跑，汇总检查不许跳过；假 Keycloak 与假后端挪到 `src/testFixtures`，单元测试与容器测试共用。

## Nacos 地址不带默认值（1.5.1 起）

去掉 dev、test、prod 三套配置里 Nacos 地址的默认值（原为开发环境 Nacos 的私网地址，公开仓库不该带）：`custom.nacos-ip` 先读 `GITHUB_NACOS_DEV_SERVER_ADDR`、再读 `GITHUB_NACOS_SERVER_ADDR`，两者都缺时启动即失败（Nacos 配置解析报 `illegal URI: http://${GITHUB_NACOS_SERVER_ADDR}/…`），不再静默连到写在仓库里的地址；值由私有引导文件 `config/application-dev.*`、托管启动的 application.properties 或同名环境变量提供。`NacosDevConfigDataOrderTest` 原来核对三套 profile 共用同一个默认地址，现改为核对两个地址变量都没给时三套 profile 都解析失败、Nacos 连接属性拿不到任何写死的 host:port。生产代码与接口不变。回滚：退回 `1.5.0`（熔断限流那一版，仍带默认地址）。

## 限流的 Redis 出错时日志带异常类名（1.5.2 起）

限流用的 Redis 不可用、回 503 时的那行 WARN，末尾加上最里层异常的类名：`限流用的 Redis 不可用，回 503：路由 <路由>，<异常类名>`。只有类名，不带异常消息和地址；限流器没记下原因时写“未知”。官方限流器自己那条出错日志带堆栈，堆栈里有 Redis 的地址，线上已在 Nacos `logging.yml` 里按日志器名 `com.kellen.config.resilience.FailClosedRedisRateLimiter` 关掉，查原因靠这一行。

- 做法：`FailClosedRedisRateLimiter` 把交给官方限流器的 Redis 客户端包一层，执行脚本出错时记下异常，每次调用各记各的。响应、状态码、计数与告警不变。
- 这个类改名或换包，要同步改 utils 模板 `ops/nacos/DEFAULT_GROUP/logging.yml` 里设成 `OFF` 的那一行并重新发布 Nacos。`FailClosedRedisRateLimiterTest` 有两条用例钉着这个名字；升级网关后官方限流器要是换了日志器，也是这里先红。
- 测试：单元测试之外，`GatewayRedisIT` 在真实的卡住与断开下核对每个被拒的请求都有这一行、末尾是异常类名。取址顺序测试另补一例 YAML 形式的私有引导文件（`config/application-dev.yml`，本机实际在用的形式）。
- 没有配置与数据库变更。回滚：退回 `1.5.1`。

## 环境由部署时给、管理端口的匿名探针（1.6.0 起）

- 三个 profile 的 Nacos 地址只读 `GITHUB_NACOS_SERVER_ADDR`，命名空间（也就是环境名）只读 `GITHUB_NACOS_NAMESPACE`，都不带默认值，仓库里不再写环境名；`GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 不再读，升级前先把私有引导文件或进程环境里的键名改过来、补上命名空间。同一份制品靠这组变量部署到任意环境：开发机用私有引导文件，服务器与容器用进程环境变量，Kubernetes 用 values 与 Secret。那一版在服务器、容器与 Kubernetes 上必须显式给 `APP_ENV=test` 或 `prod`，缺省的 `dev` 是开发机形态；1.7.0 起只有一份 `prod`，这条到此为止。`Nacos 地址不带默认值` 一节里“先读 `GITHUB_NACOS_DEV_SERVER_ADDR`”的读取顺序到此为止。
- `com:fleet-observability` 升到 `0.1.6`（utils 2.5.1 那一版的修正：安全头在请求开头写、观测过滤器异步开始后不在接口线程读响应头；其余服务经 utils 早已用上），与 CI 里检出的 utils 提交逐个模块对齐。
- `com:fleet-identity` 升到 `1.3.0`：可以用 Kubernetes 服务账号令牌向 OpenBao 取证（`fleet.security.identity.openbao.bootstrap=kubernetes`），信任包可以放在私有目录之外。
- 管理端口（17100）按策略文件的 `fleet.security.http.anonymous-probes` 放行没有证书的 `GET /actuator/health/liveness` 与 `/readiness`，记一条 `anonymous_probe`；缺省关，给 Kubernetes 的探针用。出示了证书的调用方照旧按管理路由核对，Prometheus 等其余路径不变。
- `environment` 指标标签缺省取环境名（`custom.namespace`），不再写死开发环境的名字，`observability.environment` 照旧可以覆盖。
- 回滚：退回 `1.5.2`（fleet-identity `1.2.0`）并把键名改回去（utils 的配置校验脚本只认新键名，各仓库与 utils 一起退）；策略文件里多出来的 `anonymous-probes` 旧版忽略。

## JRE 镜像里的随机源（1.6.2 起）

跟 `com:fleet-identity:1.3.1`：1.3.0 取证书续期抖动用的随机算法在 `jdk.random` 模块里，只带 JRE 的镜像没有这个模块，服务在容器里一启动就失败；1.3.1 改用 `java.util.Random`。开发机跑完整 JDK，行为不变。镜像由 utils 的可复用流水线构建，见“服务镜像”一节。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `1.6.1`（它做成的 JRE 镜像起不来），没有数据库变更。

## Nacos 连接信息写回引导配置（1.6.1 起）

Nacos 连接信息写回引导配置（维护者 2026-12-25 定）：dev、test、prod 三个 profile 的 `custom.nacos-ip`、`custom.namespace`、`custom.nacos-username`、`custom.nacos-password` 改成 `${变量:缺省值}`，拉下代码、选好 profile 就能连上，不再靠开发机上的私有文件。每个 profile 只连自己的环境：dev 连 `github-dev`、test 连 `github-test`、prod 连 `github-prod`，账号是该环境的应用账号 `<环境名>-app`；dev 与 test 带口令缺省值，生产环境还没有建、prod 的口令仍由部署给。同名变量 `GITHUB_NACOS_SERVER_ADDR`、`GITHUB_NACOS_NAMESPACE`、`GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD` 照旧可以覆盖（OS 环境变量优先于私有引导文件，私有引导文件优先于缺省值），服务器、容器与 Kubernetes 的部署方式不变。本仓库公开，写进来的地址与口令随之公开，靠的是这台 Nacos 只在内网可达；换地址或口令时 9 个服务一起改，utils 的配置校验会点名漏改的服务。`NacosDevConfigDataOrderTest` 改为核对：什么都没给时三个 profile 各自连到自己环境的缺省值，给了变量或私有文件时照旧以它们为准。生产代码与接口不变，不需要改私有文件，也不需要为这一版重启。回滚：退回 `1.6.0`（utils 的配置校验脚本只认新写法，各仓库与 utils 一起退），没有数据库变更。三个 profile 从 1.7.0 起并成一份，见下一节。

## 只有一份环境配置、按名单和比例选灰度（1.7.0 起）

维护者 2026-12-26 定：dev、test、prod 三份并成一份，只区分正常与灰度。

- 引导配置只剩 `application.yml` 与 `application-prod.yml`，缺省 profile 就是 `prod`；`application-dev.yml`、`application-test.yml` 删除，再写 `APP_ENV=dev` 或 `test` 会启动失败。连的还是原来 dev 那一套环境，四项缺省值与覆盖用的变量不变；私有引导文件改名为 `config/application-prod.yml`。
- 谁走灰度由网关按 Nacos `canary.yaml` 判断：登录名在名单里，或用户编号落在比例内。判断的代码与各服务共用一份（`com:traffic-canary:0.2.0`），名单与比例推送后不用重启。被选中的请求带一张签给目标服务的短时凭据：目标有灰度实例就去灰度实例，一个都没起来时回 503 JSON（`C0001`），不悄悄换成正常实例；目标没有灰度实例的照常去正常实例，凭据照带，由它再往下传。规则、开关顺序与排查见 utils 的 `docs/ai-coding/CANARY_SPEC.md`。
- 客户端自己带来的灰度凭据一律删掉，不再回 403；直接写到灰度实例名上的路由照旧回 403。
- 删掉开发机专用的那一套：本机请求默认走灰度（`LocalCanaryIngress`）、Nacos `local-canary.yaml`、`traffic.governance.canary.routes` 映射。
- Swagger UI 与 OpenAPI 文档改成默认关闭，不再按 profile 放行。
- 开发机的三处差别（只监听 `127.0.0.1`、不注册到 Nacos、开放接口文档）由 kellen-workspace 的启动器用环境变量给，不写在仓库的 yaml 里。
- 这一版要和 utils 2.7.0、各服务同一批版本，以及 Nacos 的 `canary.yaml`、`traffic-governance.yaml` 一起换。回滚也一起退：退回 `1.6.2`，恢复这两份 Nacos 配置。没有数据库变更。

## 服务镜像

`ci.yml` 的 `Service Image` 任务调用 utils 的可复用工作流 `service-image.yml`，把这个仓库构建成镜像，并核对镜像配置、证书能不能并入信任库、应用取不到 Nacos 配置时会不会明确失败。推送到 `main` 才发布到 GHCR（`linux/amd64` 与 `linux/arm64`，带物料清单与签名的来源证明），拉取请求和手动触发不发布。标签、按摘要引用和核对签名的办法见 utils 的 `ops/image/README.md`。

同一个镜像可以部署到任意环境。引导配置随 jar 进了镜像，所以镜像里带着连 Nacos 的缺省值，其中有应用账号的口令。部署不靠这些缺省值，`APP_ENV`、`GITHUB_NACOS_*` 等变量都在部署时给：服务器上用 utils 的 `ops/compose/services`，Kubernetes 用 utils 的 `ops/k8s/fleet`。

根目录原来的 `Dockerfile` 已删除：它以 root 运行，基础镜像没有锁定摘要。

## Nacos 配置

核心路由配置只保存在 Nacos 远程配置中心：

```text
dataId: gateway-spring.yaml
group: DEFAULT_GROUP
namespace: <NACOS_NAMESPACE>
```

网关加载 `reuse-configuration.yaml` 作为基础设施地址统一入口。`gateway-spring.yaml` 中 Redis、Nacos Discovery 等地址只引用公共变量，不直接写裸 IP：

```yaml
spring:
  data:
    redis:
      host: ${custom.infra-host}
  cloud:
    nacos:
      discovery:
        server-addr: ${custom.infra-nacos-addr}
        namespace: ${custom.namespace}
        group: ${custom.nacos-group}
```

读取远程配置：

```bash
curl -sS "http://<NACOS_ADDR>/nacos/v3/client/cs/config?dataId=gateway-spring.yaml&groupName=DEFAULT_GROUP&namespaceId=<NACOS_NAMESPACE>"
```

新增微服务时，先读取远程完整内容，再追加对应业务路由；需要进入 Swagger UI 聚合时，同步追加 `springdoc.swagger-ui.urls`，再通过 Nacos 3.x Admin API 整体发布回 Nacos。不要在仓库里新增本地 `gateway-spring.yaml` 副本。

## 构建验证

```bash
./gradlew clean test bootJar --no-daemon
```

启动本地网关：

在 gateway 仓库根目录启动。缺省 profile 就是唯一的 `prod`，Nacos 的地址、命名空间、账号、口令取 `application-prod.yml` 里的缺省值，不需要私有文件。要换成别的值时用同名的 `GITHUB_NACOS_*` 变量覆盖：OS 环境变量优先，其次是本机私有引导文件 `config/application-prod.yml`（也可用 `.yaml` 或 `.properties`；权限 `0600`，已忽略）。无需修改 `application.yml` 或预先 export。IDE working directory 也设为本仓库根目录。下面两条命令起来的网关与服务器上一样：监听全部网卡、注册到 Nacos、不开接口文档；要与 IDEA 里一样，加上 `SERVER_ADDRESS=127.0.0.1`、`SPRING_CLOUD_NACOS_DISCOVERY_REGISTER_ENABLED=false`、`GATEWAY_EXPOSURE_API_DOCS_ENABLED=true`。变量设成空串不算没提供：不报错、也不用缺省值，Nacos 客户端回落到 127.0.0.1:8848，所以私有文件与环境里不要留空的地址键。

```bash
./gradlew bootRun
```

或使用构建产物启动：

```bash
java -jar build/libs/gateway.jar
```

## 本地访问注意

本机网关默认使用 `7100`；前端与 Nacos 是独立端口。Nacos 控制台的 `18080` 只用于管理，应用连接使用 `8848`，gRPC 使用 `9848`。

```text
http://localhost:7100/actuator/health
http://localhost:7100/message/v3/api-docs
http://localhost:7100/report/v3/api-docs
```

## AI 编码入口

AI 修改本项目时必须先阅读：

1. `AGENTS.md`
2. `docs/ai-coding/README.md`
3. `docs/ai-coding/AI_CODING_GUIDE.md`
4. `docs/ai-coding/GATEWAY_CODING_SPEC.md`
5. `docs/ai-coding/NACOS_CONFIG_SPEC.md`

AI 新增或修改代码时，注释要让人看懂这段代码 AI 为什么这样写、在网关里承担什么职责，不采用机械逐行注释，也不要写过时、凑数或误导的注释；完整规则见 `docs/ai-coding/AI_CODING_GUIDE.md` 的“注释要求”小节。

## 显式 CORS 策略

网关的 `CorsFilter` 统一使用 Spring `CorsWebFilter` / `DefaultCorsProcessor`。`gateway.cors.allowed-origins` 必须逐项列出完整 HTTP(S) origin；默认空列表拒绝跨域，`*`、origin pattern、`null`、路径或嵌入凭据均不接受。无 Origin 与同源请求继续路由，不影响后端业务鉴权或 Authorization 透传。不能仅依赖 `spring.cloud.gateway.*.globalcors` 约束这一入口。

转发响应通过 Gateway 的 `HttpHeadersFilter.Type.RESPONSE` 扩展点移除下游的 `Access-Control-*`，再与网关响应合并，避免登录、租户查询等接口产生重复或冲突的 CORS 标头。后端服务仍可保留自己的直连跨域策略；网关关闭凭证时，下游也不能重新开启。非 CORS 响应标头、响应体及请求认证头保持透传。

可覆盖 `gateway.cors.allowed-methods`、`allowed-headers`、`exposed-headers`、`allow-credentials`、`max-age`。默认方法为 GET/HEAD/POST/PUT/DELETE/PATCH/OPTIONS；默认请求头保留 Authorization、Content-Type、Accept 与现有安全 trace/traffic 头，不允许任意身份头。凭证默认只对显式 origin 开启，可设 `allow-credentials=false`；不支持通配符。默认预检缓存1800秒，允许0–86400秒。非法配置失败关闭，拒绝跨域请求；策略每请求读取当前环境以支持刷新。

`CorsPolicyHttpIntegrationTest` 通过真实随机端口和 stub 后端覆盖 allowlist、未知/null origin、凭证/通配符、方法与请求头限制、同源及普通路由。本轮版本仍为1.0.7。

## HTTP安全日志与全链观测

本节写于服务版本 `1.1.7`（当时精确消费轻量 `com:fleet-observability:0.1.2`），当前版本与依赖以 `build.gradle` 为准。公共模块为 WebFlux 请求生成安全终态事件。共享日志配置必须同时设置 `logging.structured.json.context.include=false`，由固定安全成员 SPI 合并业务 KVP 与合法 trace/span 身份，避免 MDC 同名键导致 ECS 整条编码失败。未知 MDC、原始日志正文、异常正文和堆栈仍不输出；普通错误仅保留安全 logger/异常类名摘要。HTTP 正文只按路由与类型白名单投影，流式内容默认省略。

该模块仅依赖 JSON、SLF4J 和 OTel API；构建不引入完整 `utils` 或业务存储能力。CI 先独立发布轻量子模块到 Maven Local，再编译网关。固定部署包名仍为 `gateway.jar`，`applicationVersion` 纳入 `bootJar` 输入，版本变化必须重新生成 Manifest。目标环境日志、Trace、HTTP/SSE透传与原生IDE启动需要独立验收。

统一 IDEA／服务器 Jar 启动入口为 gateway 成套配置 `gateway.observability.client-span-enabled=true` 和 `otel.instrumentation.reactor-netty-1.0.enabled=false`，修复固定 agent 2.33.1 在 Gateway 分段响应体取消时遗漏出站 CLIENT 终态的问题。应用开关默认关闭；精确 alias 只停用 Reactor Netty 客户端模块，公共 Instrumenter 与 Reactor Context bridge 抑制底层重复 CLIENT，保留 Netty／WebFlux 自动 SERVER。不得改用 `otel.instrumentation.reactor-netty.enabled=false` 或 `otel.instrumentation.netty.enabled=false`，也不得只应用其中一个开关。日常继续使用原生 Spring Boot 绿叶 Run/Debug，受管入口拒绝 VM、环境变量或业务参数覆盖这组配置。

CLIENT 在真实发送前建立并注入 W3C 身份；POST 的请求头可能由入站 body 回调写出，因此通过官方 `HttpClientCustomizer` 与 `Connection.addHandlerLast`，只在真正 `HttpRequest` 的同步 write 范围恢复该请求的不可变 Context。私有 Reactor key 按请求隔离，handler 写头后自移除，取消前未写头时由框架在终止／池释放时清理；同名未知或其他请求的 handler 一律失败关闭，不读写 agent 内部 Channel 属性。已本地完成／缓存短路的 `alreadyRouted` 请求不建立 CLIENT。span 覆盖响应体写回；正常完成、主动取消和实际上游错误分别记录 success、cancelled、error，HTTP 400–599 也保持 error；只有收到真实上游响应头才记录 CLIENT HTTP 状态码，写头前取消保持未知。正文流的取消单独监听，每次逻辑请求只结束一次；不以外层 Mono 正常结束推定 SSE 已正常完成，不补造旧 trace 的缺失 parent。应用仍不建立 SDK，属性不读取 URL、目标地址、认证头、正文或异常消息。细节、官方选择器依据及回滚合同见 [监控采集与回滚](docs/fleet-observability.md)。

隔离的真实 agent 回归显式使用已有的固定制品，不自动下载，不连接 Nacos、模型或监控后台：

```bash
FLEET_TEST_AGENT=/secure/opentelemetry-javaagent-2.33.1.jar \
FLEET_TEST_PRIVACY=/secure/fleet-privacy-extension-0.1.1.jar \
./gradlew test --tests com.kellen.config.GatewayClientTracingAgentTest --no-daemon
```

本仓 CI 显式从固定公开源码构建隐私扩展、校验固定官方 agent 与两个产物的摘要，再通过上述入口运行全部四个子 JVM 用例；测试本身不下载制品、不读取私有运行配置。未提供路径的本机或外部 CI 明确跳过。用例使用两个真实回环 WebFlux 上下文和已启用的完整 HTTP 日志链，覆盖带 JSON body 的 POST 正常、活动取消、上游中断，以及同池六次复用、十二次并发、写头前取消清理后的正常请求；核对请求／响应字节、认证头透传、实际发送头及 exporter 父子 span。单次 GET 通过不能替代这一合同。测试跳过、隔离验证通过与目标环境整链验收分别报告。

## macOS 原生 DNS 运行依赖

运行制品显式携带 `netty-resolver-dns-native-macos` 的 `osx-aarch_64` classifier，版本由同一 Spring Boot/Netty BOM 管理；现有 Intel classifier 保留。该依赖不按构建宿主筛选，因此 Linux CI 打出的 Jar 也能在 Apple Silicon 上加载对应原生库。Linux 继续使用其正常平台实现，不调整 DNS 服务器、查询或回退策略。构建后应核对实际运行图和 Jar 中版本一致，并在对应架构的全新 JVM 验证原生库可用性；打包成功不代替网络、服务健康或业务验收。

本次精确对齐 `com:fleet-observability:0.1.2`，接入 Servlet ERROR 分派再次拒绝时的唯一 HTTP 终态修复；认证、响应和日志安全字段合同保持。源码与测试通过后，目标进程和追踪/日志联结仍须单独读回验收。

## BFF 登录与令牌转发（1.3.0）

第5阶段（设计见 kellen-workspace 的 `docs/superpowers/specs/2026-11-20-phase5-keycloak-design.md`），实现在 `com.kellen.config.security`，按请求的凭证分两条过滤链：

- Bearer 链：带 `Authorization: Bearer` 的请求按 Keycloak 访问令牌校验，无状态、不建会话、不要 CSRF，通过后原样转发。
- 会话链：其余请求。需要登录的页面跳到 `/oauth2/authorization/keycloak` → Keycloak 登录页 → 回调 `/login/oauth2/code/keycloak`（Keycloak 已登记 7100 与 8000 两个回调）；登录时换新会话 ID。
- 会话 Cookie `__Host-SESSION`：Secure、HttpOnly、SameSite=Lax、Path=/（本机 localhost 属安全上下文）。会话在 Spring Session（Redis 命名空间 `fleet:gateway:session`），已授权客户端（访问令牌、刷新令牌）也存在会话里，网关重启不丢登录。
- CSRF：会话请求的写操作要带 `X-XSRF-TOKEN`，值取自前端可读的 `XSRF-TOKEN` Cookie；只认请求头，不收表单参数 `_csrf`（1.3.4 起；缺省实现会先读表单正文找参数，正文被消费后转发到下游就没了）。Bearer 请求不需要。Swagger UI 开了 `springdoc.swagger-ui.csrf.enabled`，会自动带上。
- 注销：`POST /logout`（带 CSRF 头）作废网关会话（连同会话里的令牌），再跳到 Keycloak 的注销端点结束 SSO 会话（带 `id_token_hint` 与 `post_logout_redirect_uri`，回到发起注销的入口）。XHR 请求（`X-Requested-With: XMLHttpRequest`）返回 202 加 `Location`，由前端自己导航；fetch 跟随跨源跳转会被 CORS 拦下。
- 错误：未登录的页面跳转去登录；API 与 XHR 返回 401 JSON（`A0220`，`WWW-Authenticate: Bearer`）；CSRF 不对或拒绝访问返回 403 JSON（`A0301`）。
- 启动不依赖 Keycloak（1.3.4 起）：登录注册仍用 `issuer-uri`（RP 发起注销要用发现文档里的 `end_session_endpoint`），但在第一次用到时才发现，成功后一直用、失败不缓存；Bearer 校验的公钥集同样延迟取得。Keycloak 不可达时网关照常启动，登录入口回 503 JSON（`C0001`），恢复后无需重启；注销时还没发现过 Keycloak 就只结束网关会话、回本地首页。此前 Spring Boot 在启动时就取发现文档，NAS 链路断着网关起不来。
- 登录失败：回调失败跳到 `/login?error`（admin-web 的登录失败页，与前端的约定，写成显式配置）；`/login` 不要求登录，回调持续失败时不会在网关与 Keycloak 之间整页循环。
- Nacos：`gateway-spring.yaml` 新增 Keycloak 登录注册（客户端密钥是运行时占位符 `GITHUB_KEYCLOAK_GATEWAY_CLIENT_SECRET`）、资源服务器（只收 RS256，受众 `github-api`、`github-mcp`、`github-ai-agent`）、`TokenRelay` 与去 `Cookie` 的默认过滤器、会话命名空间与 Swagger UI 的 CSRF；user 路由只留 `/auth/**`。三套 profile 不再导入 `security-jwt.yaml`。
- 测试：`GatewaySecurityConfigTest` 用 MockWebServer 模拟 Keycloak（发现文档、令牌端点、JWKS）与下游服务，走真实登录（PKCE）、令牌转发、到期并发续期、Bearer 校验（受众、算法）、CSRF 与注销；其余集成测试改为带假 Keycloak 签的令牌。追踪探针的两个最小应用不装安全与会话的自动配置。
- 令牌端点超时（1.3.1）：登录回调用授权码换令牌、TokenRelay 用刷新令牌续期，都经带超时的 WebClient 访问 Keycloak 令牌端点——连接 5 秒、响应 10 秒（`gateway.oauth2.token-endpoint.connect-timeout`、`response-timeout`，与 utils 出站取令牌一致）。Spring Security 缺省的 WebClient 不限响应时间，Keycloak 卡住时登录与续期会一直挂着、占住连接；现在超时即失败，续期失败的请求不转发。`GatewaySecurityConfigTest` 用不回包的令牌端点核对两条路径都在超时内放弃。
- Nacos 账号不带默认值（1.3.2）：去掉 dev、test、prod 三套配置里 Nacos 账号与口令的默认值（原为 `nacos`，即 Nacos 管理员账号）：`custom.nacos-username`、`custom.nacos-password` 只引用 `GITHUB_NACOS_USERNAME`、`GITHUB_NACOS_PASSWORD`，缺值时启动即失败，不再静默以管理员登录（CWE-1392 默认凭据）；值由私有环境提供（IDEA 的 env 文件、Jar 的 application.properties 或容器同名环境变量）。
- 第5阶段推迟的小问题（1.3.4）：启动不依赖 Keycloak、CSRF 只认请求头、登录失败页的约定见上；Bearer 链另校验签发时间，`iat` 必须有且不能晚于当前时间 60 秒以上（Keycloak 不写 `nbf`，口径同 utils 资源服务器与 RAG 引擎的 PyJWT）。客户端注册的延迟写法照 Spring Security 的 `SupplierReactiveJwtDecoder` 与 servlet 端 `SupplierClientRegistrationRepository`（Spring Security 7 没有响应式版本）。
- 续期失败的出口（1.3.3）：TokenRelay 取不到可用访问令牌时，刷新令牌被 Keycloak 拒绝（空闲或最长期限到期、用户被停用或删除）就作废会话，单页应用的 XHR/API 请求回 401 JSON（A0230 登录已过期）由前端跳登录，整页导航回登录入口；令牌端点不可用（连接失败、超时、连接被断开）回 503 JSON（C0001）并保留会话，Keycloak 恢复后照常续期；Bearer 请求取不到签发方公钥时回 401 JSON（A0220）。三种情况都只记一行警告、不打堆栈（此前为 500 加堆栈，XHR 之后还会被转成跨源 302，前端只见网络错误）。依据 IETF《OAuth 2.0 for Browser-Based Apps》的 BFF 一节：会话令牌失效时 BFF 对 API 请求回 401，由前端发起登录。
