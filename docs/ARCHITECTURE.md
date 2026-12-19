# cordis-java 架构说明

| 项 | 内容 |
|---|---|
| 版本 | 0.3.0 |
| JDK | OpenJDK 21 |
| 依赖 | protobuf-java 3.25.6、grpc-netty-shaded / grpc-protobuf / grpc-stub 1.68.0、snakeyaml 2.6、JUnit 5（test） |
| 原则 | 轻量插件内核：只负责生命周期管理、依赖解析与上下文传播 |

## 1. 设计模型

Cordis 的设计围绕两个维度展开：

| 维度 | 含义 | 实现 |
|---|---|---|
| 时间维 | 插件对环境的所有修改都应可完整撤回 | `EffectStack` 保存可逆副作用，按 owner 隔离并以 LIFO 顺序撤销 |
| 空间维 | 组件依赖随运行时变化动态响应，作用域可隔离 | `Context` 树提供父服务继承与 `isolate` / `group` 边界；`PluginResolver` 订阅服务变化并驱动激活与撤销 |

## 2. 分层

```
┌──────────────────────────────────────────────────────────────┐
│ 运行时：GrpcTransport / DispatchExecutor / ConfigReloader      │
├──────────────────────────────────────────────────────────────┤
│ 生态：CordisConfigLoader / ServicePlugin / isolate / group     │
├──────────────────────────────────────────────────────────────┤
│ 契约：ProtoService / StubFactory / Transport / 类型化事件        │
├──────────────────────────────────────────────────────────────┤
│ 内核：Context / EffectStack / PluginResolver                  │
└──────────────────────────────────────────────────────────────┘
```

依赖方向自上而下，内核不依赖上层模块。

## 3. 核心模块

### 3.1 Context（`com.cordis.Context`）

作用域树节点，提供四类能力：

| 能力 | API | 说明 |
|---|---|---|
| 服务注册/解析 | `provide / resolve / resolveOptional / withdraw` | 沿 parent 链向上解析，`isolate` 边界阻断 |
| 副作用归属 | `effect / on / once / onTyped` | 注册自动成为 effect，`dispose` 时回收 |
| 事件传播 | `emit / emitTyped` | 沿 parent 链冒泡，`isolate` 边界阻断 |
| 生命周期 | `derive / isolate / group / intersect / plugin / unload / dispose` | `dispose` 级联回收整棵子树 |

- 服务表使用 `ConcurrentHashMap`，写入在 Context 锁内完成，解析路径无锁读取；
- 同一服务重复 `provide` 会替换旧注册并释放旧 effect，同实例重复提供不会删除服务；
- 服务可用/不可用通知沿父链冒泡，单个监听器异常不阻断其余监听器；
- `readyHooks` 由 `PluginResolver` 在依赖满足后触发一次，Context 已失效时不再执行；
- `dispose` 对子 Context 与自身 effect 分别尝试回收，失败聚合后抛出。

### 3.2 EffectStack（`com.cordis.effect`）

- `Effect`：`owner + description + undo`，`dispose()` 幂等且并发安全；
- `EffectStack`：`disposeAll()` 按 LIFO 撤销全部；`disposeOwner(owner)` 只撤销目标 owner，其余 effect 保持原相对顺序；
- undo 在锁外执行，避免回调重入死锁；单个 undo 失败不阻断其余 effect 回收。

### 3.3 PluginResolver（`com.cordis.PluginResolver`）

| 机制 | 实现 |
|---|---|
| 依赖声明 | `Plugin.inject()` / `Plugin.provides()` |
| 环检测 | DFS 三色标记，抛 `CircularDependencyException` |
| 启动顺序 | Kahn 拓扑排序 |
| 待激活状态 | 依赖未满足的插件保留为 pending |
| 响应式更新 | `onAvailable` 激活 pending 插件；`onUnavailable` 复核依赖可解析性后级联撤销；`unload` 为终态 |
| 失败处理 | 单插件失败不阻断其余插件，聚合抛出；`rollback()` 撤销全部已激活插件 |
| 清理 | `close()` 注销根 Context 上的服务监听器与服务定位器 |

Resolver 在根作用域安装服务定位器，把已激活且声明 `provides` 的插件服务接入 `resolve` 链。定位器读取 `服务名 → 插件 Context 列表` 的不可变快照，快照在激活、撤销、回滚、卸载时重建，解析路径不加 Resolver 锁。

### 3.4 插件形态

| 形态 | 类 | 生命周期 |
|---|---|---|
| 函数式 | `Plugin.apply(ctx)` | apply |
| Service 子类 | `ServicePlugin` | `setup → start(ready) → stop(dispose)`；start 失败时仍注册 stop 兜底 |
| 配置驱动 | `CordisConfigLoader` + `ConfigAware` | 从 YAML 实例化并覆盖声明、注入 options |

### 3.5 契约层

| 类/能力 | 说明 |
|---|---|
| `ProtoService` / `ProtoServiceKey` | 服务注解与 FQN 服务键（如 `cordis.demo.v1.DeviceService`） |
| `StubFactory` | JDK 动态代理，把接口调用转发到 `Transport.invoke(FQN, method, args)`；支持接口 default 方法本地执行 |
| `Transport` | `LocalTransport` 反射直调；`GrpcTransport` 使用真实 gRPC 运行时 |
| `onTyped/emitTyped` | 按事件名与声明类型过滤，父类型监听器可接收子类型消息 |

反射调用按可赋值类型选择最具体重载，出现真正歧义时显式报错；业务运行时异常原样透传，受检异常包装为 `CordisException`。

### 3.6 配置加载

```yaml
plugins:
  db:
    className: com.example.DbPlugin
    provides: [database]
    options: { ttl: 60 }
  cache:
    className: com.example.CachePlugin
    inject: [database]
    enabled: true
```

加载流程：`Yaml.load` → 白名单校验 → 反射实例化 → `ConfiguredPlugin` 覆盖 name/inject/provides 并注入 options → `PluginResolver.resolve()`。

- 默认只允许 `com.cordis` 包下的类，业务插件须通过 `CordisConfigLoader.allowPackages(...)` 放行；
- 仅使用 public 无参构造器；
- YAML 禁止重复键与递归键，限制别名数 20、嵌套深度 50、字符数上限 1,000,000；
- 加载失败时回滚已激活插件并关闭 Resolver，不残留监听器、定位器或子 Context。

### 3.7 作用域控制

| API | 语义 |
|---|---|
| `derive(name)` | 普通子作用域：继承父服务与事件 |
| `isolate(name)` | 隔离作用域：阻断向上解析与事件冒泡，自身安装的定位器仍对内部插件可见 |
| `group(name, tag)` + `intersect(tag)` | 按标签分组与选择子作用域，`intersect(null)` 匹配无标签作用域 |

### 3.8 gRPC 运行时与 streaming

- `protobuf-maven-plugin` 从 `src/main/proto/cordis/demo.proto` 生成 `DemoProto` 消息类与 `DeviceServiceGrpc` 服务类；
- `GrpcTransport` 实现 `StreamingTransport`：持有 `ManagedChannel`，同时支持 unary 与流式调用，默认启用 TLS 与 30s deadline，明文连接须显式使用 `GrpcTransport.plaintext(...)`；
- 契约接口方法使用 `@ServerStreaming` / `@ClientStreaming` / `@BidiStreaming` 标注，`StreamStub` 按注解路由到对应流模式；
- 流数据通过 `com.cordis.stream.StreamObserver<T>` 传递，由 `GrpcTransport` 桥接到 gRPC stub；
- `close()` 关闭 channel 并取消活跃流。

### 3.9 事件分发

`EventBus` 支持 `Function<Object,Object>` 型 handler（`onReduce`），`Context` 暴露四种分发模式：

| API | 语义 |
|---|---|
| `dispatchSerial(event, payload)` | 顺序调用，返回结果列表 |
| `dispatchParallel(event, payload[, timeoutMs])` | 使用有界线程池并行调用，支持超时取消 |
| `dispatchWaterfall(event, initial)` | 上一 handler 结果作为下一 handler 输入，返回最终结果 |
| `dispatchBail(event, payload)` | 第一个非 null 结果即短路返回 |

`DispatchExecutor` 使用有界队列与命名 daemon 线程，每个 Context 懒加载并在 dispose 时关闭。队列饱和或执行器已关闭时快速失败并包装为 `CordisException`；worker 内调用 `close()` 不等待自身，嵌套 `invokeAll()` 内联串行执行，避免线程饥饿；serial/waterfall/bail 与 parallel 对 handler 失败进行隔离并聚合上报。

### 3.10 配置热重载

- `ConfigReloader` 轮询配置文件内容的 SHA-256 指纹（取前 64 位），指纹与内容来自同一次读取；
- 文件变化时在独立的新代 Context 中完整加载配置，成功后原子切换引用并 dispose 旧代 Context，同时关闭旧代 Resolver；
- 新代加载失败时保留旧代，记录 `lastError` 并回调 `onError`；
- 加载失败按指数退避（上限 30s），避免坏配置按轮询周期反复重建；
- 显式 `close()` 或 root Context dispose 时自动关闭。

## 4. 并发模型

| 组件 | 保护机制 |
|---|---|
| `Context` | `ReentrantLock` 保护 children、生命周期与注册代次；服务表为 `ConcurrentHashMap`，解析无锁读 |
| `EffectStack` | `ReentrantLock`，undo 在锁外执行 |
| `EventBus` | `ConcurrentHashMap` + `CopyOnWriteArrayList` |
| `PluginResolver` | `ReentrantLock` 保护插件状态；服务快照 `volatile`，定位解析无锁读 |
| `DispatchExecutor` | 有界线程池 + 有界队列，关闭与提交竞争统一抛 `CordisException` |

锁顺序约定为 Context 锁 → EffectStack 锁（单向）。`effect/on/onReduce/onTyped/once/plugin` 的存活检查与入栈在 Context 锁内完成，避免与 `dispose` 交错；`isolate/group` 标记在父锁内随构造发布。

## 5. 插件生命周期示例

```
cordis.yml
   ↓ CordisConfigLoader
PluginResolver.register → detectCycle → topologicalOrder
   ↓ activateIfReady（依赖就绪）
Context.plugin(plugin) → derive 子 Context → plugin.apply(ctx)
   ├─ ctx.provide(FQN, impl)        → 通知 onAvailable → 激活下游插件
   ├─ ctx.on / ctx.onTyped          → 注册为 effect
   ├─ ctx.effect(undo)              → 压 EffectStack
   └─ ctx.onReady(start)            → Resolver 触发 start
   ↓
运行时：stub 调用 → Transport → Context.resolve(FQN) → 实现
   ↓ 服务 withdraw / 插件 unload
onUnavailable → 级联撤销依赖插件 → dispose 子树 → LIFO 撤销 effect → stop
```

## 6. 已知限制

- serial / waterfall / bail 为单线程执行，无超时与取消机制；
- 配置热重载使用轮询而非文件系统事件；
- ServiceListener 随 Context 回收，显式关闭由 Resolver `close()` 负责；
- gRPC 不提供连接池、重试或断路器，需要时由上层包装；
- 服务解析结果在并发撤销与服务重建时可能随时失效，调用方应按短生命周期使用；
- `Context.effect/on/provide` 的 owner 为 Context 名称，插件名与父 Context 同名时按 owner 撤销会连带清理父 Context 的注册；
- 未声明 `provides` 的插件私有服务不会暴露给 Resolver 定位器。

## 7. 构建与测试

```bash
JAVA_HOME=/opt/java/jdk /opt/maven/bin/mvn test
JAVA_HOME=/opt/java/jdk /opt/maven/bin/mvn clean package
```

测试共 139 个用例，按模块分布：

| 测试类 | 覆盖范围 |
|---|---|
| `EffectStackTest` / `EffectLifecycleTest` | LIFO、owner 隔离、并发幂等、失败隔离 |
| `ContextTest` / `ContextLifecycleTest` | 服务继承与隔离、事件、ready、unload、dispose 清理 |
| `PluginResolverTest` / `PluginLifecycleTest` / `CoeffectTest` | 拓扑排序、pending、循环检测、级联激活与撤销、回滚、定位器 |
| `ConcurrencyTest` | 并发 provide/resolve、effect、事件与解析一致性 |
| `ConfigLoadingTest` / `ConfigReloadTest` | YAML 校验与白名单、失败清理、热重载代际切换与指纹 |
| `ContractStubTest` / `TransportContractTest` | FQN 契约、动态代理 stub、反射与 varargs、类型化事件、ready |
| `PluginCompositionTest` | YAML 组合插件、ServicePlugin、作用域隔离、once |
| `GrpcTransportTest` / `StreamingGrpcTest` | gRPC unary 与 streaming 端到端、deadline 与传输行为 |
| `EventDispatchModesTest` / `DispatchPoolTest` | 四种事件分发模式、线程池、超时与关闭行为 |
