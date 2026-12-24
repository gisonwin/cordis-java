# 外部扩展指南

本指南面向在 `cordis-java` 之外开发插件的开发者。所有示例仅依赖本地安装的 Maven 制品 `com.cordis:cordis-java:0.3.0` 与 JDK 21，不需要修改内核源码。

## 1. 引入内核制品

在仓库根目录安装内核到本地 Maven 仓库：

```bash
mvn clean install
```

在你的独立工程 `pom.xml` 中声明依赖：

```xml
<dependency>
    <groupId>com.cordis</groupId>
    <artifactId>cordis-java</artifactId>
    <version>0.3.0</version>
</dependency>
```

可从 `examples/plugin-template/` 复制起点（含 `pom.xml`、源码与测试）。

## 2. 公开 API 边界

扩展代码只应依赖公开包中的类型：

| 包 | 主要公开类型 | 用途 |
|---|---|---|
| `com.cordis` | `Context`、`Plugin`、`ServicePlugin`、`PluginResolver` | 作用域、服务、事件、插件生命周期 |
| `com.cordis.effect` | `Effect`、`EffectStack` | 可逆副作用（一般通过 `Context.effect` 间接使用） |
| `com.cordis.config` | `CordisConfigLoader`、`CordisConfigLoader.ConfigAware`、`ConfigReloader` | YAML 加载与配置热重载 |
| `com.cordis.proto` | `ProtoService`、`ProtoServiceKey`、`StubFactory`、`StreamStub`、流式注解 | 服务契约、动态代理 stub |
| `com.cordis.transport` | `LocalTransport`、`GrpcTransport`、`Transport`、`StreamingTransport` | 本地反射调用与真实 gRPC 传输 |
| `com.cordis.stream` | `StreamObserver` | transport 无关的流式观察者 |
| `com.cordis.exception` | `CordisException`、`ServiceNotFoundException`、`CircularDependencyException` | 异常类型 |
| `com.cordis.dispatch` | `DispatchConfig`、`DispatchExecutor` | 事件分发模式 |

不要引用 `com.cordis.util` 等内部辅助类，也不要依赖包级私有实现；这些不属于扩展契约。

## 3. 插件形态与生命周期

### 3.1 函数式插件 `Plugin`

- `name()`：插件唯一名称；使用 YAML 加载时由配置键覆盖；
- `inject()`：依赖的服务名列表，未满足时保持 pending；
- `provides()`：对外提供的服务名列表，只有这里声明的服务会暴露给 Resolver 定位器；
- `apply(Context ctx)`：注册服务、事件与清理逻辑。

### 3.2 有生命周期插件 `ServicePlugin`

`ServicePlugin` 的 `apply` 为 `final`，内部编排三个阶段：

| 阶段 | 回调 | 时机 |
|---|---|---|
| 准备 | `protected void setup(Context ctx)` | `apply` 时注册服务/事件/effect |
| 启动 | `public void start(Context ctx)` | 依赖满足、Resolver 触发 `ready` 时 |
| 停止 | `public void stop(Context ctx)` | Context dispose 时作为 effect 自动执行 |

`start` 失败时内核仍会注册 `stop`，用于回收资源。

清理职责建议：

- 状态与资源释放优先在 `setup` 中通过 `ctx.effect(...)` 登记（如关闭连接、清空状态、停止线程池），卸载、级联撤销与热重载时按 LIFO 自动执行；
- `stop(Context)` 适合先拒绝新请求、再释放资源的停止回调；其 `service-stop` effect 在 `ready` 阶段登记，晚于 `setup` 中的 effect，因此按 LIFO 先于 `setup` effect 执行；
- 同时使用两者时需避免重复释放并保持清理幂等。

### 3.3 配置感知 `ConfigAware`

实现 `CordisConfigLoader.ConfigAware` 即可读取 YAML 中的 `options`：

```java
public final class EchoPlugin extends ServicePlugin
        implements EchoService, CordisConfigLoader.ConfigAware {

    private String prefix = "echo";

    public EchoPlugin() {
        super("echo");
    }

    @Override
    public List<String> provides() {
        return List.of("echo");
    }

    @Override
    public void configure(Map<String, Object> options) {
        Object value = options.get("prefix");
        if (value != null) {
            prefix = String.valueOf(value);
        }
    }

    @Override
    protected void setup(Context ctx) {
        ctx.provide("echo", this);
        ctx.effect("echo-session", () -> { /* 释放连接、线程池等 */ });
    }
}
```

约束：

- 插件类必须是 `public` 且具有 `public` 无参构造器；
- YAML 中非空的 `inject` / `provides` 会覆盖 Java 类中的声明，留空时沿用 Java 声明；
- `configure` 在实例创建后、激活前调用，配置热重载会创建新实例并重新调用；
- 在 `configure` 中校验 `options` 失败时直接抛出 `IllegalArgumentException` 等运行时异常。`CordisConfigLoader` 会将其包装为 `CordisException`（`cause` 为原始异常），并回滚本次加载已激活的插件、关闭 Resolver：
  ```java
  @Override
  public void configure(Map<String, Object> options) {
      Object value = options.get("limit");
      if (value != null) {
          int limit = Integer.parseInt(String.valueOf(value));
          if (limit <= 0) {
              throw new IllegalArgumentException("limit must be positive: " + limit);
          }
      }
  }
  ```
  测试中可断言 `assertThrows(CordisException.class, () -> CordisConfigLoader.load(root, badYaml))`，并确认失败后 `root.resolveOptional("服务名").isEmpty()`；
- 所有资源释放都应登记为 `ctx.effect(...)`，或使用 `ctx.on(...)` / `ctx.onTyped(...)` 这类自动归属的注册，避免卸载或重载后泄漏。

## 4. 配置加载

```yaml
plugins:
  deviceStore:
    className: com.example.telemetry.DeviceStorePlugin
    provides: [deviceStore]
    options:
      prefix: dev
      seedCount: 2
  telemetry:
    className: com.example.telemetry.TelemetryPlugin
    inject: [deviceStore]
    provides: [telemetryService]
    options:
      label: telemetry
      threshold: 50
  disabledPlugin:
    className: com.example.telemetry.GatewayPlugin
    enabled: false
```

部署方必须显式放行业务插件包，默认白名单只有 `com.cordis`：

```java
CordisConfigLoader.allowPackages("com.example");
Context root = new Context();
PluginResolver resolver = CordisConfigLoader.load(root, Path.of("cordis.yml"));
// 测试推荐将配置放入 src/test/resources/cordis.yml，并用 classpath 加载，避免依赖工作目录
// PluginResolver resolver = CordisConfigLoader.loadFromClasspath(root, "cordis.yml");
// 对应上方 YAML 中 telemetry 插件提供的服务
TelemetryService telemetry = root.resolve("telemetryService");
```

`load(root, Path)` 的相对路径基于进程当前工作目录（Maven 测试默认是工程根目录）；为保证测试可移植，优先使用 `src/test/resources` + `loadFromClasspath`。

配置加载失败时，已激活插件会回滚、Resolver 被关闭，不残留监听器、定位器或子 Context。

## 5. 服务契约与调用

推荐把跨插件/跨进程能力声明为接口并用 `@ProtoService` 指定全限定服务名：

```java
@ProtoService("example.telemetry.v1.DeviceGateway")
public interface DeviceGateway {
    String status(String deviceId);
    boolean setReading(String deviceId, int value);
}
```

提供方在 `provides` 中声明该全限定名，并通过 `ctx.provide(SERVICE, impl)` 注册实现。调用方通过公开 stub API 访问，不直接依赖实现类：

```java
DeviceGateway gateway = new StubFactory(new LocalTransport(root)).stub(DeviceGateway.class);
String status = gateway.status("dev-1");
```

需要真实 gRPC 时，将 `LocalTransport` 替换为 `GrpcTransport`（默认 TLS；明文连接显式使用 `GrpcTransport.plaintext(target)`），并负责在退出时 `close()`。stub 调用期间服务被卸载会抛出 `CordisException`。

## 6. 事件与类型过滤

```java
record TelemetryReading(String deviceId, int value) {}

root.on("telemetry.reading", payload -> System.out.println(payload));
ctx.onTyped("telemetry.reading", TelemetryReading.class,
        reading -> System.out.println(reading.deviceId()));
ctx.emit("telemetry.reading", new TelemetryReading("dev-1", 72));
```

事件沿父 Context 冒泡，监听器注册自动作为 effect 随 Context 回收；类型化监听只接收声明类型及其子类实例。

## 7. 卸载与资源回收

| 操作 | 语义 |
|---|---|
| `root.unload(pluginName)` | 按 owner 撤销 `Context` 上对应 effect，主要用于直接 `root.plugin(...)` 加载的插件 |
| `resolver.unload(pluginName)` | 从插件注册表卸载并释放其子 Context，作为终态不再自动激活；依赖它的插件会级联撤销 |
| `resolver.close()` | 注销 Resolver 在根 Context 上安装的监听器与服务定位器 |
| `root.dispose()` | 级联回收全部子 Context 与剩余 effect |

推荐退出顺序：先 `resolver.close()`，再 `root.dispose()`；单个插件提供的服务在卸载后不可再解析，调用旧引用需自行处理已关闭状态。

## 8. 配置热重载

```java
ConfigReloader reloader = new ConfigReloader(root, Path.of("cordis.yml"), 1000);
reloader.onError(error -> System.err.println("reload failed: " + error));
reloader.start();

// 测试或手动触发
if (reloader.reloadNow()) {
    Context scope = reloader.currentScope();
    DeviceStore store = (DeviceStore) scope.resolve("deviceStore");
    reloader.generation();
}
```

- 指纹未变化时 `reloadNow()` 返回 `false`；
- 新代先在独立作用域加载完成，成功后切换 `currentScope()` / `currentResolver()` 并 disposing 旧代；
- 新代加载失败时保留旧代、`lastError()` 记录错误并触发 `onError`；
- 插件应将所有资源挂在当前插件 Context 上，这样旧代 dispose 时会自动释放；
- `ConfigReloader` 自身注册为 root effect，`root.dispose()` 或 `reloader.close()` 均会关闭调度线程。

注意：重载后旧代服务引用会失效，调用方应通过 `currentScope()` 重新解析，并使用指向当前作用域的 `new LocalTransport(scope)` 创建 stub。

## 9. 测试模板

测试重点是：YAML 加载放行、服务解析、卸载后资源释放、失败不残留。测试配置放在 `src/test/resources/cordis.yml`，通过 `loadFromClasspath` 读取，避免依赖工作目录。可参考 `examples/plugin-template/src/test/java/com/example/plugin/EchoPluginTest.java`：

```java
@BeforeEach
void allowPackages() {
    CordisConfigLoader.allowPackages("com.example.plugin");
}

@Test
void loadsAndCleansUp() {
    Context root = new Context();
    PluginResolver resolver = CordisConfigLoader.loadFromClasspath(root, "cordis.yml");
    try {
        EchoService service = root.resolve("echo");
        // 断言行为
        resolver.unload("echo");
        // 断言卸载后已关闭、服务不可解析
    } finally {
        resolver.close();
        root.dispose();
    }
    assertTrue(root.children().isEmpty());
}
```

`allowPackages` 是进程级静态白名单，测试中每个用例前重复调用是安全的。

## 10. 常见问题

| 问题 | 原因与处理 |
|---|---|
| `Plugin class is not allowed by configuration whitelist` | 加载前调用 `CordisConfigLoader.allowPackages("你的包前缀")` |
| `Failed to instantiate plugin` | 插件类不是 `public`、缺少 `public` 无参构造器，或构造器抛异常 |
| `configure(...)` 中 `IllegalArgumentException` 被包装为 `CordisException` | 正常行为：加载器包装后快速失败并回滚，原异常保留在 `cause` 中 |
| 如何检查子作用域是否已全部回收 | 在 `root.dispose()` 后断言 `root.children().isEmpty()` |
| 服务已 `provide` 但 `resolve` 不到 | 检查 `provides` 是否声明；未声明 `provides` 的私有服务不会暴露给 Resolver 定位器 |
| 依赖插件一直 pending | 检查 `inject` 的服务名与上游 `provides` 完全一致，且上游已激活 |
| 卸载后调用旧引用仍能返回数据 | 插件未在 `effect` 中释放资源或未检查关闭状态；卸载/重载后应重新解析服务 |
| 调用 `root.unload(name)` 后插件仍在 resolver 中激活 | 配置加载的插件应使用 `resolver.unload(name)` |
| 重载后旧 stub 调用失败 | 旧代作用域已 dispose；改用 `reloader.currentScope()` 重建 stub |

## 11. 参考实现

- `examples/`: 设备管理、遥测、网关、配置驱动的示例应用，覆盖 YAML 加载、服务注入、stub 调用、类型化事件、级联卸载与热重载；
- `examples/plugin-template/`: 最小外部插件模板与测试模板；
- `scripts/verify-examples.sh`: 一键验证内核、示例工程、模板与示例应用输出。
