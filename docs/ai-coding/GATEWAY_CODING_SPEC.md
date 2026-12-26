# Gateway 编码规范

## 技术基线

- Java 21
- Spring Boot 4.1.3
- Spring Cloud 2025.1.5
- Spring Cloud Alibaba 2025.1.0.0
- Nacos Client 3.3.0
- Spring Cloud Gateway 5（`spring-cloud-starter-gateway-server-webflux`）
- Gradle Wrapper 9.9.1

## 服务边界

`gateway` 是入口网关，只承担基础流量职责：

- 从 Nacos 读取网关路由。
- 使用 Nacos Discovery 做服务发现。
- 通过 `lb://service-name` 转发到后端服务。
- 处理跨域预检。
- 对外 CORS 策略由网关统一产生；通过响应标头扩展点移除下游的 `Access-Control-*` 后再合并，避免重复及下游覆盖凭证策略，后端直连 CORS 配置保留。
- 使用 `RequestRateLimiter` 做网关级限流：按登录用户计数，没有登录信息时按来源 IP；限流用的 Redis 出错或超时回 503，不放行。
- 按上游服务与泳道熔断，转发设连接与等响应头超时，出错统一回 JSON（1.5.0 起，见下文「超时、熔断与出错响应」）。
- 按名单和比例把登录用户的请求分给灰度实例（1.7.0 起，见下文「灰度选路」）。
- 使用 OpenAPI Starter 聚合 OpenAPI3 文档。
- 在路由与端点分发前收敛 Actuator 与 OpenAPI 文档的公网暴露面（`SensitiveEndpointBlockFilter`）。
- 从 Nacos 远程 `logging.yml` 读取日志配置。

## 认证边界

第5阶段起登录、口令与令牌在 Keycloak，网关是 BFF（实现在 `com.kellen.config.security`）：

- 浏览器经网关登录（授权码加 PKCE），会话存 Spring Session（Redis），转发时 `TokenRelay` 把会话里的访问令牌换成 `Authorization: Bearer`；脚本与工具直接带 Bearer 令牌，网关校验后原样转发。
- 取 Keycloak 元数据与公钥有时限（1.5.0 起）：登录注册的发现、Bearer 校验（发现加取公钥）、登录回调校验 ID 令牌（取公钥）各自整体 5 秒（`gateway.oauth2.metadata-timeout`），Bearer 校验取公钥另有连接 2 秒、响应 5 秒（`gateway.oauth2.jwk-set.connect-timeout`、`response-timeout`）。超时按“取不到”处理：登录入口回 503 JSON（`C0001`），带令牌的请求回 401 JSON（`A0220`），登录回调按 `invalid_id_token` 跳登录失败页；失败不缓存，Keycloak 恢复后不用重启。ID 令牌的解码器用 Spring Security 缺省的工厂（RS256 与 OIDC 的各项校验不变），外面套整体时限：缺省工厂取公钥的 WebClient 不限响应时间，也没有换 WebClient 的入口。
- 当前用户资源入口在 `user` 服务 `/auth/current/resources`。
- 统一响应由 `utils` 的 `ApiResponse<T>` 提供；网关自己的 401/403 JSON 用同样的字段。
- 访问令牌之后的业务上下文、用户上下文、多租户上下文由 `utils` 的资源服务器与业务服务处理。

网关规则：

- 原样透传带进来的 `Authorization`、`dataSource`、租户相关请求头；会话请求的 `Cookie` 不进下游。
- 只拒绝未认证的请求（Spring Security 标准组件），不做业务权限、租户或数据范围判断。
- 不读取历史 `token` 请求头作为登录态。
- 不查询 Redis 中的用户对象或 API 权限列表。
- 不调用 `user/authUserSystem` 做二次鉴权。
- 不按 `ApiResponse.code` 判断请求能否放行。
- 不新增自写的 token、header、用户、权限或 Actuator 鉴权过滤器（BFF 只用 Spring Security 的 OAuth2 登录、资源服务器与 TokenRelay）；`SensitiveEndpointBlockFilter` 只按路径拦截、不读身份信息，不属于鉴权，不得删除或放宽。

## 注释规范

- 注释的目的是让人和下一个 AI 看懂这段代码 AI 为什么这样写、在网关里承担什么职责、守住哪条安全边界，不采用机械“每行尾部注释”，能从代码一眼看懂的语法不必注释。
- 优先用方法级 JavaDoc、配置块前置注释解释路由、跨域、请求头透传、限流等改动的网关职责和约束。
- 禁止重复语法的注释、过时注释、凑数空话，以及只把方法名翻译一遍的无信息注释；写错网关职责或安全边界结论的注释宁可不写。
- 完整注释规范见 `AI_CODING_GUIDE.md` 的“注释要求”小节。

## 路由规范

- Nacos 路由配置只保存在远程配置中心，不在仓库保留本地 YAML 副本。
- 公共限流放到 `spring.cloud.gateway.server.webflux.default-filters`，避免每条路由重复配置；额度按路由分开算。限流键写 `'#{@userKeyResolver}'`（1.5.0 起；旧的 `ipKeyResolver` 已删除，模板与网关版本要一起换），`filter.request-rate-limiter.throw-on-limit: true` 让超限交给统一出错处理回 JSON，不回空的 429。
- 当前配置 user、message、report、mcp、ai-agent、ai-memory、rag 与兜底 ai 的路由；默认过滤器依次是限流、`TokenRelay`、`RemoveRequestHeader=Cookie`。另有四条按方法拆出的长接口路由（`github-ai-chat`、`github-rag-upload`、`github-rag-validation`、`github-rag-graph-sync`），排在所属服务的通配路由之前，做法见下文「长接口怎么加」。
- 新增微服务时，让 AI 读取远程 `gateway-spring.yaml` 后追加一条路由并整体发布回 Nacos。
- 常规业务服务使用 `/{service}/**` 网关前缀，并按当前远端配置选择稳定的路径改写方式；现有 `message` 和 `report` 使用 `RewritePath`。
- `user` 服务同时支持 `/user/**` 前缀（`StripPrefix=1`）和 `/auth/**` 直达；`/oauth2/**`、`/login/**`、`/logout` 是网关自己的登录入口、回调与注销，不能配成转发路由；`/login`（登录失败页，`/login?error`）由 admin-web 提供，网关不要求登录。Keycloak 登录注册在第一次用到时才发现，不得改回启动时发现（Keycloak 不可达时网关要照常启动）。
- `message` 服务使用 `/message/**` 前缀，并通过 `RewritePath=/message/(?<segment>.*), /${segment}` 转发到后端真实路径。
- `ai` 服务当前保留 `/api/**` 直达路由，不改写路径。
- `report` 服务使用 `/report/**` 前缀，并通过 `RewritePath=/report/(?<segment>.*), /${segment}` 转发到后端真实路径。

## 超时、熔断与出错响应

1.5.0 起，依据服务韧性设计稿（kellen-workspace `docs/superpowers/specs/2026-12-15-service-resilience-design.md`「网关」一节），实现在 `com.kellen.config.resilience`。

### 超时

| 路由 | 页面等多久 | 网关等响应头 |
|---|---|---|
| 缺省（`httpclient.response-timeout`） | 10 秒 | 9 秒 |
| `POST /api/ai/chat`（`github-ai-chat`） | 还没有页面在用 | 60 秒 |
| `POST /api/rag/documents`（`github-rag-upload`） | 10 分钟 | 590 秒 |
| `POST /api/rag/documents/*/validation`（`github-rag-validation`） | 2 分钟 | 110 秒 |
| `POST /api/rag/graphs/sync`（`github-rag-graph-sync`） | 5 分钟 | 290 秒 |

- 连接超时 2 秒（`httpclient.connect-timeout: 2000`）。
- 等响应头从开始发请求算起（含上传），到收到响应头为止，不切断已经开始的流。网关总比页面早放弃，页面才显示得出网关的提示。
- ai-agent 的流式接口用缺省的 9 秒：它一收到请求就发第一行心跳。

### 长接口怎么加

1. 在 Nacos `gateway-spring.yaml` 单独加一条路由，目标服务不变；`Path` 只匹配这一个路径，再用 `Method` 限定方法，`order` 排在所属服务的通配路由之前。
2. 路由 `metadata` 写 `response-timeout`（毫秒，比页面等的时间短）和 `long-running: true`。
3. 长接口不计入熔断统计、不当试探：一个上传可能占几分钟，拿它当试探，别的请求会一直被拒。它们只在熔断打开时跟着快速失败，转成试探状态后随即放行。限流额度按路由单独算一份。

### 熔断

- `GatewayBreakerFilter`（次序 10200，选实例之后、转发之前）按上游服务与泳道熔断：目标是选中实例的服务名，灰度实例 `<服务>-canary-<标签>` 的泳道是标签，其余是 `stable`。档位与阈值来自 Nacos `traffic-governance.yaml` 的 `fleet.resilience.*`，与各服务共用 `com:fleet-resilience`，推送后不用重启。
- 只计连不上、断开和等响应头超时。上游回的 5xx 原样交给客户端，不计失败：那是服务自己的回答，内容比网关的提示准确。证书不受信任、身份不符、客户端取消都不计。
- 网关不设并发上限（`max-concurrent-calls` 对网关不生效）：它不用线程等上游，流量已由限流控制。
- 不用网关自带的 `CircuitBreaker` 过滤器：它按路由起名，分不开灰度泳道；它排在选实例之前，会把“没有实例”也算成失败。

### 限流

- `userKeyResolver`：会话与 Bearer 都取令牌主体（`sub`），键为 `user:<主体>`，同一个人用浏览器或用令牌算同一个用户；没有登录信息时按来源 IP（`ip:<地址>`），不信任代理头。
- 官方限流器在 Redis 出错时会放行，并把剩余额度写成 −1；`FailClosedRedisRateLimiter` 认出它，改成回 503。
- 官方限流器这时自己记一条带堆栈的 ERROR，堆栈里有 Redis 的地址。它的日志器按运行时的类取名，也就是 `com.kellen.config.resilience.FailClosedRedisRateLimiter`，线上在 Nacos `logging.yml` 里按这个名字设成 `OFF`。这个类改名或换包，要同步改 utils 模板 `ops/nacos/DEFAULT_GROUP/logging.yml` 并重新发布；`FailClosedRedisRateLimiterTest` 有两条用例钉着名字。出错原因由回 503 的那行 WARN 带出（1.5.2 起，见「日志规范」）。
- 触发限流写一行 `[SECURITY]` 警告：路由、限流键的摘要（SHA-256 前 12 位，同一个人的多次限流能对上，又看不出是谁）、方法、路径、来源地址与请求号，不记令牌主体与令牌。

### 出错时回什么

`GatewayErrorHandler`（次序 −2，排在 Spring Boot 缺省出错处理之前）集中生成，JSON 字段同网关的 401/403（`success`、`code`、`data`、`errorMessage`）：

| 情形 | 状态码 | 业务码 | 提示 | `Retry-After` |
|---|---|---|---|---|
| 超过限流 | 429 | A0501 | 请求太频繁，请稍后再试 | 1 |
| 限流或会话用的 Redis 不可用 | 503 | C0230 | 服务暂时不可用，请稍后再试 | 5 |
| 熔断打开 | 503 | B0220 | 同上 | 打开时长（秒，向上取整） |
| 没有可用实例、连不上 | 503 | C0001 | 同上 | 5 |
| 转发后连接断开、上游证书不受信任 | 502 | C0001 | 同上 | 不带，免得客户端重发写请求 |
| 等响应头超时 | 504 | B0100 | 处理超时，请稍后再试 | 不带 |

- 429 与 503 都带 `Cache-Control: no-store`。灰度没有实例时也按“没有可用实例”回 503 JSON（1.7.0 起）；身份不符时的 502 保持原样；开了 `spring.cloud.loadbalancer.use404` 时没有实例是 404，也不改写。
- Redis 不可用按来源计数 `fleet.gateway.redis.unavailable{source=rate_limiter|session}`，启动时就以 0 登记；告警 `FleetGatewayRedisUnavailable` 看的就是它。
- 认不得的异常、已经开始写的响应原样往后交，不改写。

## 灰度选路

1.7.0 起，规则与各服务共用一份：Nacos `canary.yaml`，判断在 `com:traffic-canary` 的 `CanaryPolicy`。怎么选人、怎么开关见 utils `docs/ai-coding/CANARY_SPEC.md`，这里只写网关要守的：

- 选人只看两样，都取自已经校验过的登录身份：登录名（`preferred_username`）与用户编号（`sub`），会话与 Bearer 一样取（`SignedInUser`，限流也用它）。不看租户、角色，也不查业务上下文。没登录的一律走正常实例。
- `TrafficGovernanceHeaderFilter` 在路由匹配之前删掉客户端带来的灰度凭据与治理头，客户端不能自己选。
- `CanaryRoutingFilter` 排在选实例（`ReactiveLoadBalancerClientFilter`）之前：被选中的请求带上签给目标服务的凭据，目标有灰度实例时把 `lb://<服务>` 换成 `lb://<服务>-canary-<标签>`。灰度实例一个都没起来时回 503，不回落。路由直接写成灰度实例名的回 403。
- 上游身份照旧按路由本身的服务名核对（灰度实例出示的是同一个服务身份），熔断按“服务 + 泳道”分开算。
- 每个能走灰度的请求记一条 `traffic.route.decision`；目标服务没有灰度版本、请求也没被选中时不记。

## 日志规范

- 仓库不保留 `src/main/resources/logback-spring.xml`。
- 日志配置统一维护在 Nacos 远程 `logging.yml`。
- 不接入 SLS、Loghub 或阿里云日志 appender。
- 不在日志配置中写入 accessKey、secretKey 等凭证。
- 转发、读会话、取 Keycloak 元数据与公钥、续期令牌失败时，日志只记最里层异常的类名，不记异常消息（1.5.0 起）：连接超时、域名解析失败等异常的消息里带着上游、Redis 或 Keycloak 的地址，安全规范不许日志里有内部服务地址。转发失败另记路由与选中实例的服务名，不记实例地址。
- 限流用的 Redis 不可用时同样只记类名（1.5.2 起）：`限流用的 Redis 不可用，回 503：路由 <路由>，<最里层异常的类名>`。官方限流器把 Redis 的异常接住了，到统一出错处理时原因链上已经没有，所以由 `FailClosedRedisRateLimiter` 在执行脚本出错时记下、随异常带过来；没记下时写“未知”。

## 路径与本机环境规范

- README、AI 规范、YAML、properties、脚本、测试、示例和 Java 代码中不得写入个人电脑绝对路径、下载目录、IDE 路径、JDK 安装路径或本机仓库完整路径。
- 需要描述同级仓库时，使用 `../user`、`../message`、`../report`、`../utils` 这类相对路径，不使用开发者机器上的完整目录。
- 需要描述可变安装目录、日志目录、临时目录或 JDK 路径时，使用环境变量、Nacos 配置、`~` 用户目录、`${user.home}`、`${java.io.tmpdir}` 或 `<PLACEHOLDER>` 占位符。
- 网关路由和基础设施地址优先使用 Nacos 公共配置变量；本地私有路径不得提交到仓库。
- 提交前必须使用 `rg` 搜索本机用户名、用户目录、仓库根目录和系统盘路径关键字，检查是否残留本机路径。

## OpenAPI 规范

- 本项目不再使用 springfox。
- 后端服务使用 OpenAPI3 `/v3/api-docs`。
- 网关不再维护自写 `/swagger-resources` Controller。
- 网关使用 Springdoc 官方 Swagger UI 做文档聚合，聚合服务列表只放 Nacos `gateway-spring.yaml`，不放本地配置副本。
- Swagger UI 统一访问入口是 `/swagger-ui/index.html`。
- 经网关访问文档受 `gateway.exposure.api-docs-enabled` 控制：只有显式设成 `true` 才放行，没配置时返回 404（1.7.0 起，不再按 profile 区分）。开发机由 kellen-workspace 的启动器打开；验证文档路径前先确认目标环境的取值。
- 各服务原始 OpenAPI 入口仍是 `/v3/api-docs`。
- 当前 `user` 服务文档地址配置为 `/user/v3/api-docs`。
- 当前 `message` 服务文档地址配置为 `/message/v3/api-docs`。
- 当前 `report` 服务文档地址配置为 `/report/v3/api-docs`。
- 新增微服务时，同步在 Nacos 远程 `gateway-spring.yaml` 维护 `spring.cloud.gateway.server.webflux.routes` 和 `springdoc.swagger-ui.urls`，保证服务前缀能转发 `/v3/api-docs` 且 Swagger UI 下拉项可用。

## 测试规范

- 新增或调整代码后执行 `./gradlew clean test bootJar --no-daemon`。
- 测试包名必须能扫描到 `com.kellen.GatewayApplication`。
- 暴露面收敛的回归测试在 `src/test/java/com/kellen/config`；新增 Actuator 端点、文档路径或路由前缀时同步补用例。
- 如测试读取本机 Nacos 配置，需确认 Nacos 已启动并说明依赖。
- 普通单元测试不要默认依赖真实 Redis、Nacos、业务服务；需要外部配置时优先 mock 或使用测试配置。
