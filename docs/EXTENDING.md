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

`cordis-java` 为聚合制品（core + config + hmr + grpc）。只需内核或配置能力时，可改为更细粒度的依赖：

```xml
<dependency>
    <groupId>com.cordis</groupId>
    <artifactId>cordis-core</artifactId>   <!-- 或 cordis-config / cordis-hmr / cordis-grpc -->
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
| `com.cordis.config` | `CordisConfigLoader`、`ConfigLoader`、`CordisConfigLoader.ConfigAware`、`ConfigReloader` | YAML 加载与配置热重载（`ConfigLoader` 为实例级白名单加载器） |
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

### 3.4 配置校验与在线更新

插件实现 `ConfigSchema`（或在 `Plugin.configSchema()` 返回校验器）即可在激活前校验并规范化 `options`，校验通过后再调用 `configure`：

```java
public final class RateLimiterPlugin extends ServicePlugin
        implements RateLimiterService, ConfigSchema, CordisConfigLoader.ConfigAware {

    private int limit = 3;

    @Override
    public Map<String, Object> validate(Map<String, Object> options) {
        int value;
        try {
            value = Integer.parseInt(String.valueOf(options.getOrDefault("limit", 3)));
        } catch (NumberFormatException e) {
            throw new ConfigValidationException("limit must be int", e);
        }
        if (value <= 0) {
            throw new ConfigValidationException("limit must be positive: " + value);
        }
        return Map.of("limit", value);
    }

    @Override
    public void configure(Map<String, Object> options) {
        limit = ((Number) options.get("limit")).intValue();
    }
    // setup/start/stop 省略
}
```

- 校验失败抛 `ConfigValidationException`（`CordisException` 子类）；校验/实例化失败发生在激活前，不会留下半初始化插件；
- `configure` 与 `plugin.config()` 收到的是配置深拷贝隔离快照，插件修改 options 不会污染配置比较或重载逻辑；
- YAML 加载的插件自动包装为 `ConfigurablePlugin`，可在线更新单个插件配置：

```java
resolver.updateConfig("rateLimiter", Map.of("limit", 8));
```

  `updateConfig` 先校验并构造新实现（不修改旧实例），再经 `replaceOrRollback` 原地重启：保留插件与下游 Context 身份，无关插件不重建；校验失败或应用失败时旧实现保持/恢复运行，错误进入生命周期统一错误通道。自定义插件可实现 `ConfigurablePlugin`（`config()` + `withConfig(options)`）接入同一机制。

  若希望配置更新不重启、保留内部状态，可额外实现 `Reconfigurable`（`ConfigurablePlugin.reconfigure` 默认会委托它）；`updateConfig` 在 `VALIDATING` 校验通过后于 `UPDATING` 状态调用 `onConfigUpdate(validatedOptions)`：返回 `true` 表示原地生效（不重新 `apply`，Context 与服务对象保持不变），返回 `false` 则回退 `withConfig` + `replaceOrRollback` 重启：

```java
public final class LimiterPlugin implements Plugin, ConfigurablePlugin, Reconfigurable {
    private volatile int limit = 3;

    public boolean onConfigUpdate(Map<String, Object> validated) {
        this.limit = ((Number) validated.get("limit")).intValue(); // 原地生效
        return true;
    }
    // config()/withConfig()/validate 等按需实现
}
```

- 原地更新成功会触发 `LifecycleListener.onUpdated(plugin, plugin)`；回退重启路径同时触发 `onReplaced` 与 `onUpdated`；
- `onConfigUpdate` 抛异常时状态回到 `ACTIVE` 并上报错误通道；钩子需自行保证失败时的状态一致性（不修改或抛出前回滚）。

### 3.5 生命周期状态与事件观测

`PluginResolver` 提供九态查询、生命周期监听、重启与等待/快照：

```java
PluginState state = resolver.stateOf("deviceStore");
Throwable failure = resolver.failureOf("deviceStore"); // 仅 FAILED 时非空
Map<String, PluginState> all = resolver.states();
PluginSnapshot snap = resolver.snapshot("deviceStore"); // state/plugin/context/failure

resolver.onLifecycle(new LifecycleListener() {
    @Override
    public void onStateChanged(String pluginName, PluginState from, PluginState to) {
        System.out.println(pluginName + ": " + from + " -> " + to);
    }

    @Override
    public void onUpdated(String pluginName, Plugin plugin) { }

    @Override
    public void onRestarted(String pluginName) { }

    @Override
    public void onError(String pluginName, Throwable error) {
        System.err.println(pluginName + " failed: " + error);
    }
});

resolver.restart("deviceStore");                  // 复用 Context 重启插件与下游
PluginState settled = resolver.awaitSettled("deviceStore", 2000); // 等待并发过渡完成
```

- 状态：`UNREGISTERED` / `PENDING` / `VALIDATING` / `LOADING` / `ACTIVE` / `UPDATING` / `UNLOADING` / `FAILED` / `DISPOSED`；过渡态按 `旧稳定态→过渡态→新稳定态` 依次发事件（激活 `PENDING→LOADING→ACTIVE`，卸载 `ACTIVE→UNLOADING→PENDING/UNREGISTERED`，更新 `ACTIVE→VALIDATING→ACTIVE→UPDATING→ACTIVE` 或回退重启）；`FAILED` 插件仍保留注册，修复后可通过 `replaceOrRollback`、`restart` 或再次 `resolve()` 恢复；
- 事件：`onRegistered`、`onStateChanged`、`onReplaced`、`onUpdated`、`onRestarted`、`onUnloaded`、`onError`；
- `onError` 为统一错误通道，接收激活/替换/配置校验/更新/卸载失败；监听器自身异常会被转投错误通道并隔离，不阻断插件状态变更（监听器回调在 Resolver 锁内执行，避免阻塞操作）；
- `awaitSettled(name, timeoutMs)` 在其他线程持有 Resolver 锁执行激活/更新/卸载时阻塞等待并返回稳定状态，超时抛 `CordisException`（`timeoutMs <= 0` 无限等待）；`snapshot(name)` 返回当前 `PluginSnapshot`。

### 3.6 异步副作用、任务与取消

```java
// 异步撤销：dispose/reset 时按 LIFO 等待 closeAsync 完成
ctx.effectAsync("flush-cache", () -> CompletableFuture.runAsync(() -> cache.flush()));

// 作用域任务：在 ctx.executor() 上执行并跟踪
CancelToken token = ctx.cancelToken();
CompletableFuture<String> future = ctx.task(() -> {
    if (token.isCancelled()) return "cancelled";
    return work();
});
token.onCancel(() -> stopWork());       // 需要主动响应取消时注册回调
CompletableFuture<String> async = ctx.taskAsync(() -> remote.fetchAsync());

// 可选：调整等待活跃任务的超时（默认 5000ms，<=0 立即强制取消）
ctx.taskTerminationTimeout(2000);
```

- `dispose()` / `resetPluginScope()` 顺序：触发 `cancelToken.cancel()` → 有界等待 `activeTasks` → 取消剩余任务并关闭 `executor` → 释放子作用域与 effect；任务可在等待期间使用 effect 资源完成收尾；
- `effectAsync` 与同步 `effect` 共用 owner/LIFO 栈，单独 `disposeOwner` 同样生效；
- 分发超时/取消：`dispatchSerial(event, payload, timeoutMs[, token])`、`dispatchWaterfall(...)`、`dispatchBail(...)` 支持超时与取消令牌；超时/取消抛 `CordisException`（消息含 `timed out`/`cancelled`），handler 自身失败仍按既有规则隔离聚合；`timeoutMs <= 0` 表示不限时。

### 3.7 服务访问契约与严格重复 provide

**inject 访问约束：**

```java
public class CachePlugin implements Plugin {
    public List<String> inject() { return List.of("database"); } // 必须声明

    public void apply(Context ctx) {
        Object db = ctx.resolve("database");       // 允许
        ctx.resolveOptional("other");              // 未声明 → ServiceAccessException
    }
}
```

- 插件 `apply(Context)` / `onReady` / 任务 / 派生作用域中通过 `ctx.resolve`、`ctx.resolveOptional` 访问服务，服务名必须在该插件 `Plugin.inject()`（或 YAML 配置 `inject`）中声明，否则抛 `ServiceAccessException`；
- 插件自身 `ctx.provide` 的服务、或插件内 `ctx.derive` 链上本地提供的服务可直接访问；声明的服务缺失时仍抛 `ServiceNotFoundException`（不是访问拒绝）；
- root 与 `root.derive/isolate/group` 等非插件作用域解析不受限；插件替换、`replaceOrRollback`、`updateConfig` 会按新实现更新策略，回滚时恢复旧实现的策略；
- 若从插件 apply 向外抛出该异常，Resolver 会将其包装为 `Plugin activation failed → Failed to apply plugin`，插件进入 `FAILED` 并将原始 `ServiceAccessException` 保留在错误链中。

**重复 provide 策略：**

```java
Context root = new Context(DuplicateServicePolicy.REJECT);
// 或 root.strictDuplicateProvide(true);
root.provide("svc", "A");
root.provide("svc", "B"); // 抛 DuplicateServiceException
```

- 默认策略 `REPLACE` 保持既有行为：同 Context 重复 `provide` 替换旧注册并撤销旧 effect；
- `REJECT` 模式沿 Context 树动态继承（可在子作用域单独 `strictDuplicateProvide(false)` 覆盖回 `REPLACE`）：同 Context 重复提供抛 `DuplicateServiceException`；Resolver 激活/替换时若插件 declared `provides` 与其它活跃插件冲突，也会失败并进入 `FAILED`/回滚；
- 子作用域提供与父作用域同名的服务属于本地遮蔽，允许（不视为重复冲突）。

**运行时注册作为事实来源（可选）：**

默认只有声明了 `provides()` 的服务才对其他插件可见；若希望以插件 `ctx.provide` 实际注册为准（即使漏写 `provides()` 也能被定位并驱动下游激活），在 Resolver 上开启：

```java
PluginResolver resolver = new PluginResolver(root).trackProvidedServices(true);
```

开启后，插件 `apply` 中实际注册的服务名会并入定位器与依赖可用性传播；未开启时保持「声明为准」的既有语义。

### 3.8 按服务名 realm 隔离与 intercept 元数据

```java
// 按服务名隔离 realm：仅 database 切换 realm，同 label 跨作用域共享
Context blue = root.isolate("database", "blue");
Context bluePeer = root.isolate("database", "blue");
blue.provide("database", "BLUE-DB");
String db = bluePeer.resolve("database"); // BLUE-DB
root.resolve("database");                 // 仍解析默认 realm

// 匿名 realm 每次独立
Context anonymous = root.isolateService("database");
anonymous.provide("database", "ANON-DB");

// 拦截元数据：返回子作用域，不修改父作用域
Context shaded = root.intercept("database", Map.of("timeout", 100))
        .intercept("database", Map.of("timeout", 200, "trace", true));
Map<?, ?> meta = (Map<?, ?>) shaded.resolveIntercept("database"); // timeout=200, trace=true
```

- `isolate(serviceName, realmLabel)` 只影响该服务的 `provide/withdraw/resolve`，其它服务与事件行为保持继承；`realmLabel == null`（`isolateService`）每次生成唯一匿名 realm；
- 标签 realm 服务存放在根 Context 共享注册表中：同 label 的任意作用域（包括兄弟作用域）共享实例；不同 realm 互相不可见；同 realm 重复 `provide` 抛 `DuplicateServiceException`；provider `withdraw`/dispose 会移除该 realm 绑定（连同 effect 写入）；
- `PluginResolver` 在带标签 realm 的 scope 上可正常工作：插件 Context 继承 realm 映射，其 `provide` 写入共享注册表，`resolveOptional` 按 realm 判定依赖可用性；严格重复模式下不同 realm 提供同名服务互不冲突；
- `intercept(serviceName, metadata)` 返回派生 Context；`resolveIntercept(serviceName)` 沿祖先链从根到近日合并 Map（后覆盖前），遇到非 Map 配置取最近标量值，最后叠加当前绑定插件的 `Plugin.injectMetadata(serviceName)`（最高优先级）；派生/隔离/插件 Context 继承父级链，插件替换/重载会更新绑定插件元数据；
- 边界：无 JS Proxy 使用点追踪，需在当前 Context 上显式调用 `resolveIntercept`；标签 realm 解析不经过 `ServiceLocator`（与默认层级解析相互隔离）。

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

gRPC 增强配置示例：

```java
GrpcTransport transport = GrpcTransport.plaintext("host:9090", 5000)
        .withRetry(3, 50)                       // UNAVAILABLE/DEADLINE_EXCEEDED/RESOURCE_EXHAUSTED 退避重试
        .withCircuitBreaker(5, 10_000)          // 连续失败 5 次打开 10s，冷却后半开探测
        .withBearerToken("secret")              // 自动附加 Authorization: Bearer secret
        .withInterceptor(myClientInterceptor);
transport.registerStub(FQN, DeviceServiceGrpc.newBlockingStub(channel));
// 单调用 deadline 覆盖 transport 默认值
transport.invoke(FQN, "query", args, DemoProto.QueryResponse.class, 200L);

// 连接池：多 channel 轮询 + 按 channel 缓存 stub
GrpcTransport pool = GrpcTransport.plaintextPool("host:9090", 4, 5000);
pool.registerStubFactory(FQN, ch -> DeviceServiceGrpc.newBlockingStub(ch));
```

- 重试与熔断仅作用于 unary `invoke`；流式调用不重试/不熔断；熔断在冷却后只放行一个 HALF_OPEN 探测；
- 拦截器/鉴权要求注册的 stub 为 `AbstractStub`（protoc 生成的 stub 均满足），否则抛 `CordisException`；
- `close()` 关闭连接池中的全部 channel 并取消活跃流。

## 6. 事件与类型过滤

```java
record TelemetryReading(String deviceId, int value) {}

root.on("telemetry.reading", payload -> System.out.println(payload));
ctx.onTyped("telemetry.reading", TelemetryReading.class,
        reading -> System.out.println(reading.deviceId()));
ctx.emit("telemetry.reading", new TelemetryReading("dev-1", 72));
```

事件沿父 Context 冒泡，监听器注册自动作为 effect 随 Context 回收；类型化监听只接收声明类型及其子类实例。

扩展能力：

```java
// prepend：插入同事件监听器头部；global：跨 isolate 边界继续向祖先接收
root.on("audit", payload -> audit(payload), new EventOptions(true, false));
root.on("telemetry.reading", payload -> metrics(payload), new EventOptions(false, true));

// 异步并发发射：监听器在作用域 executor 上并行执行，全部完成后聚合失败
root.emitAsync("telemetry.reading", reading)
        .whenComplete((v, err) -> { /* err != null 表示至少一个监听器失败 */ });
root.emitAsyncTyped("telemetry.reading", reading);

// Context 级错误通道：同步/异步监听器失败均会上报（错误监听器自身异常被忽略）
root.onError(error -> System.err.println("event listener failed: " + error));
```

- `prepend`/`global` 适用于 `on` / `once` / `onTyped` / `onReduce`，dispatch 系列 reducer 收集同样遵循 `global` 与 `isolate` 规则；
- 同步 `emit`/`emitTyped` 仍会在监听器失败时聚合抛出（保持既有行为），同时上报 `onError`；异步 emit 通过 future 异常完成并上报 `onError`；
- 错误除上报 `onError` 监听器外，还会以 `internal/error` 事件沿父链冒泡（常量 `Context.INTERNAL_ERROR_EVENT`），供插件统一订阅错误流；
- 异步 emit 复用 `Context.executor()`，随 Context dispose 关闭；需要取消语义时在监听器内检查 `ctx.cancelToken()`；
- 逐监听器过滤：`new EventOptions(prepend, global, ctx -> ...)` 或 `EventOptions.DEFAULT.withFilter(ctx -> ...)`，回调参数为事件发射来源 Context；
- 对象级事件使用 `EventEmitter`（`ctx.emitter()` 或 `new EventEmitter(ownerCtx)`）：

```java
EventEmitter emitter = new EventEmitter(root);
List<String> log = new ArrayList<>();
emitter.on("state", payload -> log.add("root"));
emitter.on(childCtx, "state", payload -> log.add("child")); // childCtx 释放自动注销
emitter.emit("state", "x");
emitter.emitAsync("state", "y").get();

emitter.onCascade("request", (payload, next) -> "wrap(" + next.get() + ")");
Object result = emitter.cascade("request", "req", () -> "terminal"); // wrap(terminal)

emitter.onReduce("query", key -> null);
emitter.onReduce("query", key -> "value");
Object answer = emitter.bailAsync("query", "k").get();
emitter.close(); // 或 root.dispose() 自动关闭
```

- 对象级事件与 Context 全局事件总线相互隔离；`on/onTyped/once/onReduce/onCascade` 支持指定订阅者 Context（不传则绑定 emitter owner），订阅者卸载自动退订；
- `cascade` 的 `next.get()` 只能调用一次（重复抛 `CordisException`）；不调用 next 即短路剩余监听器与 terminal；监听器失败聚合抛出并上报 owner 错误通道。

## 7. 卸载与资源回收

| 操作 | 语义 |
|---|---|
| `root.unload(pluginName)` | 按 owner 撤销 `Context` 上对应 effect，主要用于直接 `root.plugin(...)` 加载的插件 |
| `root.replacePlugin(plugin)` / `replacePlugin(name, plugin)` | 原地替换直接 `root.plugin(...)` 加载的插件，复用其子 Context；失败自动恢复旧实现（由 `PluginResolver` 管理的插件请使用 Resolver 的 `replace`/`replaceOrRollback`） |
| `resolver.unload(pluginName)` | 从插件注册表卸载并释放其子 Context，作为终态不再自动激活；依赖它的插件会级联撤销 |
| `resolver.replace(plugin)` / `replace(name, plugin)` | 组件级热替换：复用原插件 Context 身份原地重启被替换插件，下游依赖者按层序原地重启，无关插件不重建 |
| `resolver.replaceOrRollback(plugin)` / `replaceOrRollback(name, plugin)` | 同 `replace`，但新实现重启失败时自动恢复旧实现与下游并保留 Context，失败仍抛出 |
| `resolver.close()` | 注销 Resolver 在根 Context 上安装的监听器与服务定位器 |
| `root.dispose()` | 级联回收全部子 Context 与剩余 effect |

推荐退出顺序：先 `resolver.close()`，再 `root.dispose()`；单个插件提供的服务在卸载后不可再解析，调用旧引用需自行处理已关闭状态。

热替换仅替换已加载的插件实例（不做类/字节码级热更新）。新实现依赖不满足时插件回落 pending，依赖重新出现后自动激活；新实现 apply/ready 失败时会回滚其部分副作用并释放旧作用域，插件保持注册但未激活，可再次 `replace` 或 `resolve` 重试；无关插件保持运行。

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

按插件增量热重载（保留未变更插件的状态与 Context 身份）：

```java
IncrementalConfigReloader reloader =
        new IncrementalConfigReloader(root, Path.of("cordis.yml"), 1000);
reloader.onReload(resolver -> System.out.println("generation=" + reloader.generation()));
reloader.onError(error -> System.err.println("reload failed: " + error));
reloader.start();

// 配置变更后，未变更插件不重启；变更插件走 replaceOrRollback；删除/禁用卸载；新增注册
DeviceStore store = (DeviceStore) reloader.scope().resolve("deviceStore");
```

- 使用 WatchService 文件事件监听配置所在目录，并以轮询内容指纹兜底；`reloadNow()` 可手动触发；
- 配置解析/白名单/实例化在变更前预校验，失败不触碰运行状态；变更期失败回滚到上一版配置；
- 首次加载失败会回收临时作用域；失败按指数退避（上限 30s），旧配置继续服务；
- 仍需要整代隔离（旧引用整体失效、蓝绿切换）时继续使用 `ConfigReloader`。

## 9. 插件代码热重载

```java
PluginHotReloader hot = new PluginHotReloader(root, resolver, 500);
hot.onError(error -> System.err.println("reload failed: " + error));
hot.add("greeter", "com.example.GreeterPlugin", Path.of("plugins/greeter/classes"));
hot.start();
```

- 插件类需实现 `Plugin`、public 且有无参构造器；`add` 指定的槽位名即 `replace` 使用的插件名；
- `add` 可在 `start` 前或后调用（启动后立即加载）；`add(name, className, options, classpath)` 会经 `ConfigSchema` 校验并注入 `ConfigAware`；多个插件共享 classes 目录时使用 `addFiltered(name, className, options, fileFilter, classpath)` 按文件过滤指纹；
- 轮询 classpath（目录或多个 jar）内容指纹，变化时用新的 `PluginClassLoader` 加载类，再经 `resolver.replaceOrRollback` 原地替换，保留原插件 Context 身份；
- 加载或应用失败时由 `replaceOrRollback` 恢复旧版本并保留原 Context 继续运行，记录 `lastError()` 并回调 `onError`；修复后可再次变化自动重试或用 `reloadNow(name)` 手动触发；
- `close()` 或 root dispose 会卸载受管插件并关闭类加载器；`PluginClassLoader.isClosed()` 与 `reloader.openLoaderCount()` 可用于诊断/泄漏验证，关闭后的类加载器可被 GC 回收；
- 边界：共享内核/契约类应在父加载器（主机 classpath）中；不支持类结构变更后的原地字节码重定义。

## 10. 测试模板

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
