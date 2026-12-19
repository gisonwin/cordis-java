# 外部可用性验证报告

| 项 | 内容 |
|---|---|
| 日期 | 2026-12-19 |
| 内核版本 | `com.cordis:cordis-java:0.3.0`（JDK 21，Maven 3.9+） |
| 验证入口 | `./scripts/verify-examples.sh` |
| 状态 | 自举与内部演练通过；外部通道 AI 模拟实现（EXT-01）技术验收通过；真实人类外部开发者试用尚未进行 |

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
- 内核 `src/` 与根 `pom.xml` 无改动。

## 2. 内部演练

内核作者在 `/tmp/cordis-trial-rehearsal` 按 `docs/USABILITY_TRIAL.md` 完成过一次限流插件演练，`mvn test` 通过，耗时约 13 秒，仅使用公开 API。该记录只用于预检，不等同于外部试用。

## 3. 外部通道实现（EXT-01，AI 模拟）

外部通道 AI 于 2026-12-19 19:57–19:59 在 `/tmp/cordis-trial-external` 独立完成限流插件任务，使用 `com.cordis:cordis-java:0.3.0` 制品，未修改内核。原始测试日志 `/tmp/cordis-trial-external/mvn-test.log` 为 3 个测试全部通过（Maven 7.339s）；复核者离线复跑 `mvn -o clean test` 同样 3/3 通过（Maven 8.589s，wall time 约 13.1s），日志保存于 `/tmp/cordis-trial-external/verify-review.log`。

参与者的全部 import 仅包含 `Context`、`ServicePlugin`、`PluginResolver`、`CordisConfigLoader`、`CordisException` 及 JDK/JUnit 5 类型；未发现阻塞外部插件开发的 API 缺口。参与者自述未阅读内核源码、首次测试因断言笔误失败，这些过程信息无法从产物独立核验。

试用发现的 4 项文档与模板问题已同步修正：

- 在 `docs/EXTENDING.md` §3.3、§10 说明 `configure` 异常的包装与回滚行为，并补充测试示例；
- 在 `README.md` 的 API 表补充 `children()`，并在 `docs/EXTENDING.md` §10 说明用途；
- 模板测试改用 `src/test/resources/cordis.yml` 与 `loadFromClasspath`，同步更新模板 README 和 `docs/EXTENDING.md` §4、§9；
- 在 `docs/EXTENDING.md` §3.2 明确 `ctx.effect` 与 `stop()` 的清理分工及 LIFO 顺序。

## 4. 结论

参考实现自举与外部通道 AI 模拟实现的技术验收均已通过，内核无需改动，修正文档与模板后验证脚本重新通过。若正式验收要求真实人类外部开发者参与，仍需完成一次人类试用并在此追加记录。
