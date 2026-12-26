# GitHub 环境配置入口规范

个人项目与美联公司开发环境分别维护。代码只用 main（正式主干）和短功能分支，不再建 test、preprod 长期分支（见 `BRANCHING_SPEC.md`）；Git 分支不切换 Spring profile 或 Nacos namespace，也不代表环境已部署。公共约定以 utils 的 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md` 为准，这里只写本仓库用得到的。

引导配置只有两个文件。原来的 dev、test、prod 三份并成了一份（维护者 2026-12-26 定），不要再加别的 profile：

| 文件 | 内容 |
|---|---|
| `application.yml` | 端口、服务名、缺省分组、`spring.profiles.active: ${APP_ENV:prod}` |
| `application-prod.yml` | 连 Nacos 的四项、config 与 discovery 的绑定、`spring.config.import` 清单 |

`APP_ENV` 不用给，缺省就是唯一的 `prod`，本机、服务器、容器、Kubernetes 都一样。网关自己没有灰度实例，它按 Nacos `canary.yaml` 把请求分给各服务的灰度实例，规则见 utils 的 `docs/ai-coding/CANARY_SPEC.md`。开发机的三处差别（只监听 `127.0.0.1`、不注册到 Nacos、开放接口文档）由 kellen-workspace 的启动器用环境变量给，不写进仓库的 yaml。

连 Nacos 的四项写在 `application-prod.yml` 里当缺省值（维护者 2026-12-25 定，不要再去掉），拉下代码就能连上，都能用同名变量覆盖：

| 配置键 | 取值 |
|---|---|
| `custom.nacos-ip` | `${GITHUB_NACOS_SERVER_ADDR:<现在这台 Nacos 的 host:port>}` |
| `custom.namespace` | `${GITHUB_NACOS_NAMESPACE:github-dev}` |
| `custom.nacos-username` | `${GITHUB_NACOS_USERNAME:github-dev-app}` |
| `custom.nacos-password` | `${GITHUB_NACOS_PASSWORD:<应用账号的口令>}` |

- 命名空间 ID 就是环境名。现在只有一套环境，名字沿用最早的 `github-dev`，它就是正式在用的那一套。账号是应用账号，不是管理员。
- 本仓库公开，写在这里的地址与口令随之公开，靠的是这台 Nacos 只在内网可达。换地址或口令时 9 个服务一起改，utils 的配置校验会点名漏改的服务。
- 覆盖时进程环境变量优先，其次是工作目录下私有的 `config/application-prod.yml`（也可用 `.yaml` 或 `.properties`；并存时以 `.properties` 为准；权限 0600，已加入 `.gitignore`），都没有才用缺省值。服务器、容器与 Kubernetes 用进程环境变量（Kubernetes 经 values 与 Secret）。IDE 的 working directory 必须是本仓库根目录，`bootRun` 默认就是。
- 变量设成空串不算没提供：不报错、也不用缺省值，Nacos 客户端把空地址回落到 127.0.0.1:8848、把空命名空间当成 public。不要留空的键。
- `GITHUB_NACOS_DEV_SERVER_ADDR`、`GITHUB_NACOS_DEV_NAMESPACE` 与更早的 `NACOS_NAMESPACE` 都不再读。不得指向公司 dev 临时替代。

真实中间件、业务开关和密钥都在 Nacos，不将业务配置搬回引导配置。

config 与 discovery 共用 custom.nacos-ip/custom.namespace。Dubbo、Nacos AI Registry 和 Prompt SDK 也必须显式引用它们；独立 SDK 的 username/password 不能假设继承 Spring Cloud 配置。Gateway 不承担业务认证。

个人环境的可提交模板、私有渲染、CAS 发布、数据库与统一 X File Storage 入口统一见同级 utils/ops/README.md。渲染用的私有输入保存在 ~/.config/kellen-github/，不进 Git。前端不连接 Nacos，后端 base URL 沿用 http://localhost:7100。

当前个人 Nacos 的控制台使用 18080，Spring Cloud/SDK server-addr 使用 8848，客户端 gRPC 使用 9848；控制台 URL 不能直接作为 server-addr。管理员账号与别的凭据只放在部署方的私有输入里（本机私有文件、目标机的环境文件或集群 Secret），不进仓库。

只读校验：在 utils 运行 python3 ops/scripts/verify_configuration.py。发布前读回旧配置，已有内容更新必须 CAS；发布后逐项读回，不能以命令成功代替运行验收。

## 服务间熔断与超时（1.5.0 起）

下表是网关 1.5.0 新用到或改过取值的键，“改后”一栏说改了怎样生效：`fleet.resilience.*` 在 Nacos 推送后整组重读，校验通过才换上；`gateway-spring.yaml` 里等响应头的全局时长每个请求现读，路由元数据与限流参数在推送后路由重建时读，都不用重启；建 HTTP 客户端、Redis 连接与 Keycloak 校验时读一次的，改了要重启网关。“没配时”指 Nacos 与本地都没写这个键时代码或库的取值，模板值是 utils `ops/nacos` 里提交的值。

| 键 | 在哪 | 没配时 | 模板值 | 改后 |
|---|---|---|---|---|
| `fleet.resilience.mode` | `DEFAULT_GROUP/traffic-governance.yaml` | off | enforce（2026-12-23 起；上线时先 observe） | 推送后生效 |
| `fleet.resilience.breaker.window-type`、`window-size`、`minimum-calls`、`failure-rate`、`open-duration` | 同上 | count、10、5、50、10s | 同左 | 推送后生效 |
| `fleet.resilience.targets."[目标]".*`（个别目标另设；网关的目标是服务名，如 `rag`） | 同上 | 无 | `{}` | 推送后生效 |
| `spring.cloud.gateway.server.webflux.httpclient.connect-timeout`（毫秒） | `DEFAULT_GROUP/gateway-spring.yaml` | Netty 30 秒 | 2000 | 重启网关（建 HTTP 客户端时读一次） |
| `spring.cloud.gateway.server.webflux.httpclient.response-timeout` | 同上 | 不限 | 9s | 推送后生效（每个请求现读） |
| 路由 `metadata.response-timeout`（毫秒）、`metadata.long-running`（四条长接口） | 同上 | 用全局的等响应头时长；不是长接口 | 60000–590000、true | 推送后生效（路由重建） |
| `spring.cloud.gateway.server.webflux.filter.request-rate-limiter.throw-on-limit` | 同上 | false（回空的 429） | true | 推送后生效（路由重建） |
| 缺省过滤器 `RequestRateLimiter` 的 `key-resolver` | 同上 | 网关里唯一的 `KeyResolver`，1.5.0 起即 `userKeyResolver` | `'#{@userKeyResolver}'` | 推送后生效（路由重建） |
| `gateway.oauth2.metadata-timeout`（取 Keycloak 发现文档；Bearer 校验、登录回调校验 ID 令牌连同取公钥，整体时限） | `gateway-spring.yaml`（模板未写） | 5s | — | 重启网关 |
| `gateway.oauth2.jwk-set.connect-timeout`、`response-timeout`（Bearer 校验取公钥） | 同上（模板未写） | 2s、5s | — | 重启网关 |
| `spring.data.redis.timeout` | `DEFAULT_GROUP/redis.yaml` | Lettuce 60 秒 | 1s | 重启网关 |
| `spring.data.redis.connect-timeout` | 同上 | 10 秒 | 2s | 重启网关 |

- 网关模板的限流键改成 `'#{@userKeyResolver}'`，旧的 `ipKeyResolver` 在 1.5.0 已删除：这次上线模板与网关版本一起换，先停网关再发布，回滚时两样一起退。表里“推送后生效”的几项，日常调值不用重启。
- 开关只管熔断，表里的超时不随它变；网关不设并发上限，`fleet.resilience.max-concurrent-calls` 对网关不生效。全部键见 utils 的 `docs/ai-coding/ENVIRONMENT_CONFIG_SPEC.md`「服务间熔断与超时（2.5.0 起）」。
