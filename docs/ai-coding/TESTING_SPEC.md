# 测试分层规范

## 定位

`gateway` 是 Spring Cloud Gateway 服务。测试重点是真实路由、断言、过滤器、请求头透传、跨域和 OpenAPI 文档转发，不测试业务服务内部逻辑。

## 主流分层

- 单元测试：Predicate、Filter、配置转换、小工具，使用 JUnit 5 + AssertJ。
- Gateway 集成测试：使用 `@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)` + `WebTestClient` 发真实 HTTP 请求。
- 路由转发测试：使用 stub backend、mock server 或测试服务，验证路径改写、请求头透传和响应转发。
- E2E 测试：真实 Nacos、真实后端服务、真实网关链路放到独立 integration profile 或测试环境。

## assertThat 规则

`assertThat` 是断言工具，可以继续使用。判断测试是否充分，看被断言的数据是否来自真实网关链路，而不是看是否用了 `assertThat`。

## 网关测试要求

- 新增或修改路由时，必须有真实 HTTP 级别测试覆盖匹配路径、目标 URI、Path Rewrite 和转发结果。
- 修改请求头、认证头、租户头、版本号、流量泳道等透传逻辑时，必须用 `WebTestClient` 验证真实 header。
- 修改 Swagger/OpenAPI 聚合时，必须验证网关文档路径返回可读结果。
- 网关不得在测试中补业务鉴权逻辑；业务鉴权测试归后端服务。

## 外部环境

- 单元测试（`test`）不连接真实 Nacos、Redis 或后端服务：Keycloak 用 MockWebServer 替身 `FakeKeycloak`，后端用 JDK 自带 HTTP 服务器替身 `StubBackend`。两者放在 `src/testFixtures`（`java-test-fixtures` 插件），单元测试与容器测试共用。
- 用到中间件的测试一律是 `src/integrationTest` 里以 `IT` 结尾的容器测试，由 utils 的子制品 fleet-test-support 起临时容器，只在 CI 上实际跑；本机没有 Docker 时整类跳过。现有 `GatewayRedisIT`：网关接真实 Redis，中间隔着 Toxiproxy，造超限、卡住、断开与恢复。
- CI 的汇总检查（`scripts/check-integration-tests.py`，utils 同名脚本的副本，要改先改 utils 再同步，两边 `cmp` 一致）核对每个 `*IT` 类都实际跑了、没有跳过，报告不早于本次检出。`integrationTest` 套件设 `outputs.upToDateWhen { false }`：本仓库开着构建缓存，不设的话会直接回放上次的结果，一个容器都不起也全绿。
- 不连 NAS，也不需要测试凭据：容器口令与令牌主体由 fleet-test-support 的 `TestSecrets` 随机生成。
- 涉及网络、并发、超时的容器测试，合入前在分支上用 `workflow_dispatch` 连跑三次，全绿才合（代替本机连续三轮）。
- 容器测试要留下实测值（例如 Redis 卡住后多久回 503）时，用 `System.out` 打一行以“实测 ”开头的文字：`integrationTest` 只把这类行转到构建日志，CI 成功时也看得到；其余标准输出照旧只进测试报告（报告只在失败时上传）。
- 完整网关 E2E（真实 Nacos、真实后端服务、真实网关链路）不进 CI，在独立测试环境里做，结果单独记录。
- 不把测试依赖的真实账号、密钥或生产配置写入仓库。

## 测试稳定性

- 测试结果只能由输入决定，不依赖真实时间、线程调度、连接复用、端口、执行顺序或本机遗留状态。需要时间的逻辑注入 `Clock`；等待异步结果用有总时限的条件等待，不用固定 `Thread.sleep` 赌时序。
- 限流用 Redis 的时间补令牌，只取整秒（Spring Cloud Gateway 的限流脚本取 `redis.call('TIME')[1]`），测试注入不了时钟：断言放行多少时，发之前、发完各读一次 Redis 的时间，按“容量 + 每秒补充数 × 跨过的整秒数”算最多放行多少，发出的比它多才断言有 429，不赌一口气发完不过 1 秒。做法见 `GatewayRedisIT`。
- 本地 HTTP 桩服务每个测试独占随机端口，并在 `@AfterEach` 停止。同一测试对同一被测实例请求多次时，桩响应设 `Connection: close`，不依赖 JDK `HttpServer` 的 keep-alive 连接回收时序。更复杂的桩可评估 MockWebServer 或 WireMock，新增依赖按依赖变更处理。
- 被测服务起真端口时只绑回环地址：`build.gradle` 给 `test` 任务统一设了 `server.address=127.0.0.1`；另开管理端口的用例自己写 `management.server.address=127.0.0.1`，容器测试自己写 `server.address=127.0.0.1`。绑全部网卡时，本机别的程序若占着同号的回环端口，会把用例的请求接走。要先挑一个空端口时，也在回环地址上挑。
- 连接池、事件循环、静态单例、系统属性等进程级共享状态，不能成为测试之间的隐含依赖；用到时写明隔离方式，不依赖测试类或测试方法的执行顺序。
- 新增或修改涉及网络、并发、超时、流式的测试，合并前本机连续三轮运行该测试类全部通过：`./gradlew test --rerun --tests '<测试类全名>'`。
- 偶发失败按缺陷处理：先查明原因再修，不用自动重试、放宽断言、`@Disabled` 或删除测试换取通过。确需临时禁用时，在注解里写明原因与恢复条件，并在交付说明中列出。
- 本机 macOS 通过不代表 CI 的 Linux 通过；只在一个平台验证过的结论要写明平台。

## 必跑命令

```bash
./gradlew clean test
```

`./gradlew clean build` 还会跑 `integrationTest`（`check` 依赖它）；本机没有 Docker 时容器测试整类跳过，以 CI 的汇总检查为准。
