# 外部可用性验证报告

| 项 | 内容 |
|---|---|
| 日期 | 2026-12-19（最近更新 2026-12-22） |
| 内核版本 | `com.cordis:cordis-java:0.3.0`（JDK 21，Maven 3.9+） |
| 验证入口 | `./scripts/verify-examples.sh` |
| 状态 | 自举与内部演练通过；两次外部通道试用（EXT-01、EXT-02）通过；测试稳定性问题已修复；真实人类外部开发者试用尚未进行 |

## 1. 验证结果

最近一次 `./scripts/verify-examples.sh` 退出码 `0`：

| 环节 | 测试数 | 结果 |
|---|---|---|
| 内核 `mvn clean install` | 139 | 通过，0 失败/错误/跳过 |
| `examples` 集成测试 | 3 | 通过 |
| `examples/plugin-template` 测试 | 1 | 通过 |
| 示例应用 `exec:java` 输出断言 | 10 项 | 全部匹配 |

输出与预期一致（见 `examples/README.md`），覆盖插件激活、设备列表、stub 查询与写入、类型化事件、网关卸载以及存储与遥测资源释放。

公开 API 边界检查：

- `examples/src` 与 `examples/plugin-template/src` 仅 import `com.cordis` 公开类型、JDK 与 JUnit 5，未引用 `com.cordis.util` 等内部辅助类；
- 示例与模板均通过独立 `pom.xml` 依赖已安装的内核制品编译运行；
- 示例与模板的源码及各自 `pom.xml` 无改动。

## 2. 内部演练

内核作者按 `docs/USABILITY_TRIAL.md` 在仓库外临时工程完成过一次限流插件演练，`mvn test` 通过，耗时约 13 秒，仅使用公开 API。该记录只用于预检，不等同于外部试用。

## 3. 外部通道试用（EXT-01）

参与者于 2026-12-19 在仓库外独立临时工程完成限流插件任务，使用 `com.cordis:cordis-java:0.3.0` 制品，未修改内核。测试日志（路径已脱敏）归档于 `docs/evidence/usability/ext-01-mvn-test.log`，3 个测试全部通过（Maven 7.339s）；复核者离线复跑 `mvn -o clean test` 同样 3/3 通过（Maven 8.589s，wall time 约 13.1s），日志归档于 `docs/evidence/usability/ext-01-verify-review.log`。

全部 import 仅包含 `Context`、`ServicePlugin`、`PluginResolver`、`CordisConfigLoader`、`CordisException` 及 JDK/JUnit 5 类型；未发现阻塞外部插件开发的 API 缺口。参与者未阅读内核源码，首次测试因断言笔误失败后自行修正，该过程信息无法从产物独立核验。

试用发现的 4 项文档与模板问题已同步修正：

- 在 `docs/EXTENDING.md` §3.3、§10 说明 `configure` 异常的包装与回滚行为，并补充测试示例；
- 在 `README.md` 的 API 表补充 `children()`，并在 `docs/EXTENDING.md` §10 说明用途；
- 模板测试改用 `src/test/resources/cordis.yml` 与 `loadFromClasspath`，同步更新模板 README 和 `docs/EXTENDING.md` §4、§9；
- 在 `docs/EXTENDING.md` §3.2 明确 `ctx.effect` 与 `stop()` 的清理分工及 LIFO 顺序。

## 4. 外部通道试用（EXT-02）

参与者于 2026-12-22 在仓库外独立临时工程（包名 `com.example.trial`）按 `docs/USABILITY_TRIAL.md` 完成限流插件任务，仅依赖 `com.cordis:cordis-java:0.3.0` 制品与公开文档/模板，未修改内核。测试日志归档于 `docs/evidence/usability/ext-02-mvn-test.log`，3 个测试全部通过（Maven 8.058s，wall time 约 14s，BUILD SUCCESS）。

实现包含：`RateLimiterService` 接口（`allow`/`used`）、`RateLimiterPlugin`（`ServicePlugin` + `ConfigAware`，`provides=[rateLimiter]`，读取 `options.limit` 默认 3 且非法值抛 `IllegalArgumentException`，`setup` 中经 `ctx.effect` 登记关闭状态）、`cordis.yml`（`limit:2`）与 `cordis-invalid.yml`（`limit:-1`）。测试覆盖：按 key 独立限流（`allow("a")` 前两次 true、第三次 false、`used("a")==2`）、不同 key 独立计数、卸载后关闭并抛异常、服务不可再解析、非法 limit 加载失败并回滚、退出时 `resolver.close()` + `root.dispose()`。

复核：

- 全部 import 仅 `Context`、`ServicePlugin`、`PluginResolver`、`CordisConfigLoader`、`CordisException` 与 JDK/JUnit 5 类型，未使用非公开 API；
- 内核 `src/` 与根 `pom.xml` 无改动；
- 未发现新的 API 缺口或文档阻塞点。

## 5. 测试稳定性修复

按 `docs/ARCHITECTURE.md` 和 `docs/EXTENDING.md` 过了一遍内核实现和 139 个用例，实现和文档对得上，但测试本身有几处不稳定：

- `ConfigReloadTest` 的 `CounterPlugin` 用了静态计数，用例之间清不干净，换个执行顺序就挂（按方法名排序跑时 `reloaderLoadsInitialAndSwapsGenerationOnChange` 报 `expected: <[gen1]> but was: <[ok, x, x, gen1]>`）。加了个 `@BeforeEach` 清空。
- 几个用例的超时卡得太死，放宽了；轮询截止从 `currentTimeMillis()` 换成 `nanoTime()`，免得系统时间被调的时候出问题。主要是 `DispatchPoolTest` 的 50ms 提交超时、`ConfigReloadTest` 的 3s 截止、几个 5s 的等待。
- 并发用例里的线程池、gRPC 用例里的 server/channel，断言失败时有几率收不干净，统一补了 `finally` 兜底。
- `CordisConfigLoader` 补了个 `disallowPackages`，跟 `allowPackages` 对称，方便测试之间还原白名单（`com.cordis` 不允许移除）。

验证：默认顺序和按方法名排序都是 139/139，`DispatchPoolTest` 连跑 10 次全过，`./scripts/verify-examples.sh` 退出码 0。内核除了 `CordisConfigLoader` 加了这一个方法，其余没动。

## 6. 结论

自举、内部演练和两次外部通道试用（EXT-01、EXT-02）都通过了，测试里发现的稳定性问题也已修掉。如果正式验收要有真实人类外部开发者参与，还得补一次人类试用，结果再追加到这里。
