# 示例工程

`examples/` 是一个独立 Maven 工程，仅依赖本地安装的内核制品 `com.cordis:cordis-java:0.3.0`，包名统一为 `com.example.telemetry`。它演示如何在外部包中编写、加载、调用与卸载 Cordis 插件。

## 目录结构

| 文件 | 说明 |
|---|---|
| `DeviceStore` / `InMemoryDeviceStore` / `DeviceStorePlugin` | 设备存储服务与 `ServicePlugin` 实现，配置 `prefix`、`seedCount` |
| `TelemetryService` / `TelemetryPlugin` | 依赖 `deviceStore` 的遥测服务，注册清理 effect，配置 `label`、`threshold` |
| `DeviceGateway` / `DeviceGatewayImpl` / `GatewayPlugin` | `@ProtoService` 契约与网关实现，通过 `ctx.emit` 发送类型化事件 |
| `TelemetryReading` | 事件负载 record |
| `TelemetryApplication` | 应用入口：加载 `cordis.yml`、解析服务、stub 调用、卸载与资源回收 |
| `src/main/resources/cordis.yml` | 三类插件的配置组合 |
| `plugin-template/` | 可复制的最小外部插件模板与测试模板 |
| `ExampleApplicationTest` | 端到端、级联卸载与热重载集成测试 |

## 运行

先安装内核到本地仓库：

```bash
JAVA_HOME=/opt/java/jdk /opt/maven/bin/mvn -q install -DskipTests
```

再构建并运行示例：

```bash
cd examples
JAVA_HOME=/opt/java/jdk /opt/maven/bin/mvn test
JAVA_HOME=/opt/java/jdk /opt/maven/bin/mvn -q exec:java
```

预期输出：

```text
pluginsActivated=true
devices=[dev-1, dev-2]
statusBefore=telemetry:dev-1:-1:ok
setReadingAccepted=true
statusAfter=telemetry:dev-1:72:alert
telemetryRecords=1
events=[TelemetryReading[deviceId=dev-1, value=72]]
gatewayUnloaded=true
storeClosed=true
telemetryClosed=true
```

也可以从仓库根目录运行一键脚本：

```bash
./scripts/verify-examples.sh
```

外部扩展说明与试用任务见 `docs/EXTENDING.md`、`docs/USABILITY_TRIAL.md`。
