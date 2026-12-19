# 外部可用性试用任务

## 1. 目的

验证仅凭公开文档、最小模板与已构建的内核 Maven 制品，外部开发者能否独立完成一个真实业务插件，而不需要阅读或修改内核源码、不依赖内部 API。重点记录 API 缺口、文档歧义与阻塞点。

## 2. 参与者与环境

| 项 | 要求 |
|---|---|
| 参与者 | 未参与内核实现的外部 Java 开发者（记录匿名编号与背景） |
| 环境 | JDK 21 + Maven 3.9+，仓库根目录已执行 `mvn install` |
| 材料 | `README.md`、`docs/EXTENDING.md`、`examples/plugin-template/`、`examples/` 与内核制品 `com.cordis:cordis-java:0.3.0` |
| 约束 | 不修改 `src/` 内核源码；源码只引用 `com.cordis` 公开类型；独立工程放在临时目录或 `work/` 下 |

若暂无外部参与者，可先由内核作者按本任务做一次内部洁净演练，但在报告中必须标注为“内部演练”，不能视为外部验证通过。

## 3. 任务：实现限流服务插件

在独立 Maven 工程（包名 `com.example.trial`）中完成以下需求：

1. 定义服务接口 `RateLimiterService`：
   - `boolean allow(String key)`：每个 key 最多允许前 `limit` 次返回 `true`，之后返回 `false`；
   - `int used(String key)`：返回该 key 已放行次数，未知 key 返回 0。
2. 实现插件 `RateLimiterPlugin`：
   - 名称 `rateLimiter`，向外提供名为 `rateLimiter` 的服务；
   - 读取配置 `options.limit`（默认 3，非法值应报错或回退并在测试中说明）；
   - 使用 `ServicePlugin` 生命周期，把所有状态清理挂在 `Context.effect` 或等价可逆注册上；
   - 卸载或关闭后，`allow` / `used` 调用应抛出明确运行时异常。
3. 编写 `cordis.yml` 并通过 `CordisConfigLoader` 加载：
   - 配置 `plugins.rateLimiter.className`、`provides: [rateLimiter]`、`options.limit: 2`；
   - 加载前放行 `com.example.trial`。
4. 编写 JUnit 5 测试：
   - 加载成功并通过 `Context.resolve("rateLimiter")` 获取服务；
   - `allow("a")` 前两次为 `true`、第三次为 `false`，`used("a")` 为 2；
   - 不同 key 独立计数；
   - `resolver.unload("rateLimiter")` 后插件状态关闭、旧引用调用抛异常、服务不可再解析；
   - 退出时调用 `resolver.close()` 与 `root.dispose()`。
5. 运行 `mvn test` 并保留完整输出与耗时。
6. 记录：
   - 实际耗时与遇到的阻塞；
   - 是否使用任何非公开 API 或修改内核源码；
   - 文档中缺失、含糊或与实现不一致之处；
   - 至少一条对模板或文档的改进建议。

可选加分项：再实现一个依赖 `rateLimiter` 的插件验证级联卸载，或用 `@ProtoService` 接口 + `StubFactory` 暴露限流服务。

## 4. 验收检查

- [ ] 独立工程可仅靠本地内核制品编译、测试通过；
- [ ] 全部 import 来自 `com.cordis` 公开包与 JDK/JUnit；
- [ ] `git status` 显示内核 `src/` 无改动；
- [ ] 测试覆盖正常计数、独立 key、卸载清理；
- [ ] 记录表完整填写，问题与建议已记录。

## 5. 记录表模板

| 字段 | 填写内容 |
|---|---|
| 参与者编号 / 背景 | |
| 日期与开始/结束时间 | |
| 是否阅读内核源码 | |
| 使用的文档/模板 | |
| 任务完成情况（全部/部分/失败） | |
| `mvn test` 结果与耗时 | |
| 是否使用非公开 API | |
| 阻塞点 | |
| 文档问题（位置 + 现象） | |
| 改进建议 | |
| 观察者复核（文件列表、import 检查、内核 `src/` 无改动） | |
