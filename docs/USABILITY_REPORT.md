# 外部可用性验证报告

| 项 | 内容 |
|---|---|
| 日期 | 2026-12-19（最近更新 2026-12-24） |
| 内核版本 | `com.cordis:cordis-java:0.3.0`（JDK 21，Maven 3.9+） |
| 验证入口 | `./scripts/verify-examples.sh` |
| 状态 | 内部演练与两次外部通道试用（EXT-01、EXT-02）通过；测试稳定性问题已修复；未进行真实人类外部开发者试用 |

## 1. 验证结果

`./scripts/verify-examples.sh` 最近一次退出码 `0`：

| 环节 | 测试数 | 结果 |
|---|---|---|
| 内核 `mvn clean install` | 152 | 通过，0 失败/错误/跳过 |
| `examples` 集成测试 | 3 | 通过 |
| `examples/plugin-template` 测试 | 1 | 通过 |
| 示例应用 `exec:java` 输出断言 | 10 项 | 全部匹配 |

`examples/README.md` 中的 10 项输出断言均匹配，覆盖插件激活、设备列表、stub 查询与写入、类型化事件、网关卸载以及存储与遥测资源释放。

公开 API 边界：

- `examples/src` 与 `examples/plugin-template/src` 仅 import `com.cordis` 公开类型、JDK 与 JUnit 5，未引用 `com.cordis.util` 等内部辅助类；
- 示例与模板均通过独立 `pom.xml` 依赖已安装的内核制品编译运行；
- 示例与模板的源码及各自 `pom.xml` 未改动。

## 2. 内部演练

服务作者按 `docs/USABILITY_TRIAL.md` 在仓库外临时工程完成限流插件演练：`mvn test` 通过，耗时约 13 秒，仅使用公开 API。该演练不计入外部试用。

## 3. 外部通道试用（EXT-01）

参与者于 2026-12-19 在仓库外独立临时工程完成限流插件任务，使用 `com.cordis:cordis-java:0.3.0` 制品，未修改内核。测试日志（路径已脱敏）归档于 `docs/evidence/usability/ext-01-mvn-test.log`：3 个测试通过（Maven 7.339s）；复核者离线复跑 `mvn -o clean test` 3/3 通过（Maven 8.589s，wall time 约 13.1s），日志归档于 `docs/evidence/usability/ext-01-verify-review.log`。

全部 import 仅包含 `Context`、`ServicePlugin`、`PluginResolver`、`CordisConfigLoader`、`CordisException` 及 JDK/JUnit 5 类型；未发现阻塞外部插件开发的 API 缺口。

根据试用结果修正了 4 项文档与模板问题：

- 在 `docs/EXTENDING.md` §3.3、§10 说明 `configure` 异常的包装与回滚行为，并补充测试示例；
- 在 `README.md` 的 API 表补充 `children()`，并在 `docs/EXTENDING.md` §10 说明用途；
- 模板测试改用 `src/test/resources/cordis.yml` 与 `loadFromClasspath`，同步更新模板 README 和 `docs/EXTENDING.md` §4、§9；
- 在 `docs/EXTENDING.md` §3.2 明确 `ctx.effect` 与 `stop()` 的清理分工及 LIFO 顺序。

## 4. 外部通道试用（EXT-02）

参与者于 2026-12-22 在仓库外独立临时工程（包名 `com.example.trial`）按 `docs/USABILITY_TRIAL.md` 完成限流插件任务，仅依赖 `com.cordis:cordis-java:0.3.0` 制品与公开文档/模板，未修改内核。测试日志归档于 `docs/evidence/usability/ext-02-mvn-test.log`：3 个测试通过（Maven 8.058s，wall time 约 14s，BUILD SUCCESS）。

试用实现组成：

- `RateLimiterService` 接口：`allow` / `used`；
- `RateLimiterPlugin`：`ServicePlugin` + `ConfigAware`，`provides=[rateLimiter]`，读取 `options.limit`（默认 3，非法值抛 `IllegalArgumentException`），`setup` 中通过 `ctx.effect` 登记关闭状态；
- 配置：`cordis.yml`（`limit:2`）与 `cordis-invalid.yml`（`limit:-1`）。

试用测试覆盖：按 key 独立限流（`allow("a")` 前两次 true、第三次 false，`used("a")==2`）、不同 key 独立计数、卸载后关闭并抛异常、服务不可再解析、非法 limit 加载失败并回滚、退出时 `resolver.close()` + `root.dispose()`。

复核结果：

- 全部 import 仅 `Context`、`ServicePlugin`、`PluginResolver`、`CordisConfigLoader`、`CordisException` 与 JDK/JUnit 5 类型，未使用非公开 API；
- 内核 `src/` 与根 `pom.xml` 无改动；
- 未发现新的 API 缺口或文档阻塞点。

## 5. 测试稳定性修复

当时内核 139 个用例与 `docs/ARCHITECTURE.md`、`docs/EXTENDING.md` 核对一致，修复的稳定性问题如下：

- `ConfigReloadTest` 的 `CounterPlugin` 使用静态计数且用例间未清理，执行顺序变化时失败（按方法名排序时 `reloadSwapsOnChange` 报 `expected: <[gen1]> but was: <[ok, x, x, gen1]>`）；增加 `@BeforeEach` 清空。
- 部分用例超时过紧，已放宽；轮询截止从 `currentTimeMillis()` 改为 `nanoTime()`，主要涉及 `DispatchPoolTest` 的 50ms 提交超时、`ConfigReloadTest` 的截止（现为 10s）和几个 5s 等待。
- 并发用例的线程池和 gRPC 用例的 server/channel 在断言失败时可能清理不彻底，已补 `finally`。
- `CordisConfigLoader` 增加 `disallowPackages`，与 `allowPackages` 对称，用于测试还原白名单（`com.cordis` 不可移除）。

默认顺序和按方法名排序当时均为 139/139（当前内核 152 个用例），`DispatchPoolTest` 连跑 10 次通过，`./scripts/verify-examples.sh` 退出码 0。

## 6. 总结

内部演练与两次外部通道试用（EXT-01、EXT-02）通过；公开 API 边界检查未发现缺口；测试稳定性问题已修复（当前内核 152 个用例）。真实人类外部开发者试用尚未进行。
