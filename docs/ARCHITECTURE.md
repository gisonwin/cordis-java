# cordis-java 架构说明

| 项 | 内容 |
|---|---|
| 版本 | 0.3.0 |
| JDK | OpenJDK 21 |
| 模块 | cordis-core / cordis-config / cordis-hmr / cordis-grpc / cordis-java（聚合） |
| 依赖 | core 无外部运行时依赖；grpc 依赖 protobuf-java 4.37.1、grpc-* 1.86.0；config 依赖 snakeyaml 2.7；JUnit 5.14.5（test） |
| 原则 | 轻量插件内核：只负责生命周期管理、依赖解析与上下文传播 |

## 1. 设计模型

Cordis 的设计围绕两个维度展开：

| 维度 | 含义 | 实现 |
|---|---|---|
| 时间维 | 插件对环境的所有修改都应可完整撤回 | `EffectStack` 保存可逆副作用，按 owner 隔离并以 LIFO 顺序撤销 |
| 空间维 | 组件依赖随运行时变化动态响应，作用域可隔离 | `Context` 树提供父服务继承与 `isolate` / `group` 边界；`PluginResolver` 订阅服务变化并驱动激活与撤销 |

## 2. 分层与模块

```
┌──────────────────────────────────────────────────────────────┐
│ cordis-hmr  ：PluginClassLoader / PluginHotReloader            │
│ cordis-grpc ：GrpcTransport / ProtoService / StubFactory       │
│ cordis-config：CordisConfigLoader / ConfigLoader / Reloader    │
├──────────────────────────────────────────────────────────────┤
│ cordis-core ：Context / EffectStack / PluginResolver / Fork    │
│              ServiceKey / ServiceRef / Injection / Event*      │
└──────────────────────────────────────────────────────────────┘
```

依赖方向自上而下：`cordis-core` ← `cordis-config` ← `cordis-hmr`；`cordis-core` ← `cordis-grpc`。内核不依赖 gRPC/protobuf/YAML/热重载。`cordis-java` 为聚合制品，向下兼容旧依赖。

## 3. 核心模块

### 3.1 Context（`com.cordis.Context`）

作用域树节点，提供四类能力：

| 能力 | API | 说明 |
|---|---|---|
| 服务注册/解析 | `provide / resolve / resolveOptional / withdraw` | 沿 parent 链向上解析，`isolate` 边界阻断 |
| 副作用归属 | `effect / effectAsync / on / once / onTyped / onReduce` | 注册自动成为 effect，`dispose` 时按 LIFO 回收，异步 undo 会等待完成 |
| 事件传播 | `emit / emitTyped / emitAsync / emitAsyncTyped` | 沿 parent 链冒泡；`EventOptions(prepend,global)` 控制顺序与跨 `isolate` 接收；失败上报 `onError` 通道 |
| 异步任务与取消 | `executor / task / taskAsync / cancelToken / taskTerminationTimeout` | 作用域 daemon 线程池与代际取消令牌；dispose/reset 取消令牌、等待活跃任务并在超时后强制取消 |
| 生命周期 | `derive / isolate / group / intersect / plugin / replacePlugin / unload / dispose` | 直接加载的插件支持原地替换（复用子 Context），`dispose` 级联回收整棵子树 |

- 服务表使用 `ConcurrentHashMap`，写入在 Context 锁内完成，解析路径无锁读取；
- 统一解析入口：`resolve/resolveOptional` 均经 `resolveRaw` 单一查找路径，顺序固定为「标签 realm 注册表 → 沿父链的本地服务 → 该作用域安装的 ServiceLocator（后装优先）→ 遇 `isolate` 边界停止」。realm、定位器、`InjectPolicy`（访问控制）与 `intercept` 元数据（配置元信息）是分层关注点而非相互竞争的解析机制；
- 插件作用域通过 `InjectPolicy` 绑定 `Plugin.inject()` 集合：`resolve/resolveOptional` 未声明且非自身/派生链本地服务时抛 `ServiceAccessException`；root 与普通 `derive/isolate/group` 作用域不受限；替换/回滚/配置更新会切换策略；
- 按服务名 realm：`isolate(serviceName, realmLabel)` 创建子 Context 并在继承的 `realmOverrides` 中覆盖该服务标签；标签 realm 绑定存入根 Context 共享 `realmRegistry`（serviceName → realmKey → binding），同 label 跨作用域可见、与默认父子层级解析互不干扰；匿名 label 每次生成唯一 token；标签绑定同样作为 effect 随 provider 回收/withdraw 清理；同 realm 重复 provide 抛 `DuplicateServiceException`；
- 拦截元数据：`intercept(serviceName, metadata)` 返回子 Context 继承不可变 `interceptConfig` 链；`resolveIntercept` 自根到近日合并 Map（非 Map 取最近值）并叠加当前绑定插件的 `injectMetadata(serviceName)`（最高优先级）；派生/隔离/插件 Context 继承父级链；
- 重复 `provide` 默认 `DuplicateServicePolicy.REPLACE` 替换旧注册并释放旧 effect；`Context(DuplicateServicePolicy.REJECT)` 或 `strictDuplicateProvide(true)` 开启严格模式并沿父子链继承：同 Context 重复提供抛 `DuplicateServiceException`，Resolver 激活/替换时拒绝与其它活跃插件 declared `provides` 冲突；
- 服务可用/不可用通知沿父链冒泡，单监听器异常不阻断其余；通知在锁外发出，并发变更下可能交错，监听器需以实际可解析性为准；
- `readyHooks` 由 `PluginResolver` 在依赖满足后触发一次，Context 已失效时不再执行；
- `dispose` 对子 Context 与自身 effect 分别尝试回收，失败聚合后抛出。

### 3.2 EffectStack（`com.cordis.effect`）

- `Effect`：`owner + description + undo`（同步 `AutoCloseable` 或异步 `AsyncEffect`），`dispose()`/`disposeAsync()` 幂等且并发安全；异步 undo 在回收时阻塞等待完成；
- `EffectStack`：`disposeAll()` 按 LIFO 撤销全部；`disposeOwner(owner)` 只撤销目标 owner，其余 effect 保持原相对顺序；`pushAsync` 支持异步 effect；
- 插件注册 effect 使用 `"plugin:" + 插件名` 作为 owner；
- undo 在锁外执行；单条失败不影响其余回收。

### 3.3 PluginResolver（`com.cordis.PluginResolver`）

| 机制 | 实现 |
|---|---|
| 依赖声明 | `Plugin.inject()` / `Plugin.provides()` |
| 环检测 | DFS 三色标记，抛 `CircularDependencyException` |
| 启动顺序 | Kahn 拓扑排序 |
| 待激活状态 | 依赖未满足的插件保留为 pending |
| 响应式更新 | `onAvailable` 激活 pending 插件；`onUnavailable` 复核依赖可解析性后级联撤销；`unload` 为终态 |
| 服务事实来源 | `trackProvidedServices(boolean)`：开启后以插件 `ctx.provide` 实际注册名为准（未声明 `provides()` 也进入定位器与可用性传播），消除声明/注册双源不一致；默认关闭保持既有语义 |
| 失败处理 | 单插件失败不阻断其余插件，聚合抛出；`rollback()` 撤销全部已激活插件 |
| 组件热替换 | `replace(name, plugin)` 在原插件 Context 上原地重启被替换插件，下游依赖者按层序原地重启；无关插件不重建；新依赖不满足回落 pending；apply/ready 失败回滚副作用并释放作用域，插件保持注册可重试；`replaceOrRollback` 在失败时自动恢复旧实现与下游并保留 Context |
| 配置更新 | `updateConfig(name, options)`：校验/规范化 → `VALIDATING` 阶段 → `UPDATING` 阶段调用 `ConfigurablePlugin.reconfigure`（`Reconfigurable` 原地生效不重启），否则回退 `withConfig` + `replaceOrRollback`；失败回滚旧实现并上报错误 |
| 重启与等待 | `restart(name)` 复用 Context 重启插件及下游；`awaitSettled(name, timeoutMs)` 等待并发过渡完成；`snapshot(name)` 返回状态/实现/Context/失败原因快照 |
| 状态与事件 | `PluginState` 九态：UNREGISTERED/PENDING/VALIDATING/LOADING/ACTIVE/UPDATING/UNLOADING/FAILED/DISPOSED；`onRegistered/onStateChanged/onReplaced/onUpdated/onRestarted/onUnloaded/onError` 回调，监听器异常进入统一错误通道且不阻断核心流程 |
| 清理 | `close()` 注销根 Context 上的服务监听器与服务定位器 |

Resolver 在根作用域安装服务定位器，把已激活且声明 `provides` 的插件服务接入 `resolve` 链。定位器读取 `服务名 → 插件 Context 列表` 的不可变快照，快照在激活、撤销、回滚、卸载时重建，解析路径不加 Resolver 锁。

### 3.4 插件形态

| 形态 | 类 | 生命周期 |
|---|---|---|
| 函数式 | `Plugin.apply(ctx)` | apply |
| Service 子类 | `ServicePlugin` | `setup → start(ready) → stop(dispose)`；start 失败时仍注册 stop 兜底 |
| 配置驱动 | `CordisConfigLoader` + `ConfigAware` | 从 YAML 实例化并覆盖声明、注入 options |
| 原地更新器 | `Reconfigurable`（`ConfigurablePlugin.reconfigure`） | `updateConfig` 校验通过后在 `UPDATING` 状态调用 `onConfigUpdate(validated)`，返回 true 原地生效，false 回退重启 |

### 3.5 契约层

| 类/能力 | 说明 |
|---|---|
| `ProtoService` / `ProtoServiceKey` | 服务注解与 FQN 服务键（如 `cordis.demo.v1.DeviceService`） |
| `StubFactory` | JDK 动态代理，把接口调用转发到 `Transport.invoke(FQN, method, args, returnType)`；支持接口 default 方法本地执行 |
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

- 默认只允许 `com.cordis` 包下的类，业务插件须通过 `CordisConfigLoader.allowPackages(...)` 放行；新代码推荐实例级 `ConfigLoader`（`new ConfigLoader().allowPackages(...)`，独立白名单，避免进程级全局可变状态），`CordisConfigLoader` 静态方法保留为进程级默认实例；
- 仅使用 public 无参构造器；
- 可选的配置校验接口 `ConfigSchema`（`Plugin.configSchema()` 默认在插件实现 `ConfigSchema` 时取自身）在 `configure`/激活前校验并规范化 `options`，校验失败抛 `ConfigValidationException`；options 以深拷贝隔离传入 `configure` 与 `config()` 快照；
- 由 YAML 加载的插件统一包装为 `ConfigurablePlugin`，支持 `resolver.updateConfig(name, options)` 在线更新；
- YAML 禁止重复键与递归键，限制别名数 20、嵌套深度 50、字符数上限 1,000,000；
- 加载失败时回滚已激活插件并关闭 Resolver，不残留监听器、定位器或子 Context。

### 3.7 作用域控制

| API | 语义 |
|---|---|
| `derive(name)` | 普通子作用域：继承父服务与事件 |
| `isolate(name)` | 整子树隔离作用域：阻断向上解析与事件冒泡，自身安装的定位器仍对内部插件可见 |
| `isolate(serviceName, realmLabel)` / `isolateService(serviceName)` | 按服务名 realm 隔离：仅该服务切换到标签/匿名 realm，同 label 跨作用域共享，其它服务/事件保持继承 |
| `intercept(serviceName, metadata)` / `resolveIntercept(serviceName)` | 拦截元数据子作用域链与合并解析（Map 浅合并，插件 `injectMetadata` 优先） |
| `group(name, tag)` + `intersect(tag)` | 按标签分组与选择子作用域，`intersect(null)` 匹配无标签作用域 |

### 3.8 gRPC 运行时与 streaming

- `protobuf-maven-plugin` 从 `cordis-grpc/src/main/proto/cordis/demo.proto` 生成 `DemoProto` 消息类与 `DeviceServiceGrpc` 服务类；
- `GrpcTransport` 支持 unary 与 streaming，默认 TLS 与 30s deadline，明文需显式使用 `GrpcTransport.plaintext(...)`；
- 单调用 deadline：`Transport.invoke(..., timeoutMs)` 默认方法由 `GrpcTransport` 覆盖，覆盖 transport 级 deadline；
- 重试：`withRetry(maxAttempts, backoffMs)` 对 `UNAVAILABLE`/`DEADLINE_EXCEEDED`/`RESOURCE_EXHAUSTED` 退避重试（流式不重试）；
- 熔断器：`withCircuitBreaker(failureThreshold, openMs)` 三态 CLOSED/OPEN/HALF_OPEN，冷却后单探测恢复，作用于 unary invoke；
- 连接池：`plaintextPool/securePool` 或多 channel 注入；`registerStubFactory/registerAsyncStubFactory` 按 channel 轮询创建并缓存 stub；
- 拦截器与鉴权：`withInterceptor(ClientInterceptor...)`、`withBearerToken/withAuthToken` 通过 stub 拦截器附加 `Authorization: Bearer ...`；
- 契约接口方法使用 `@ServerStreaming` / `@ClientStreaming` / `@BidiStreaming` 标注，`StreamStub` 按注解路由到对应流模式；
- 流数据通过 `com.cordis.stream.StreamObserver<T>` 传递，由 `GrpcTransport` 桥接到 gRPC stub；
- `close()` 关闭全部 channel 并取消活跃流。

### 3.9 事件分发

`EventBus` 支持 `Function<Object,Object>` 型 handler（`onReduce`），`Context` 暴露四种分发模式：

| API | 语义 |
|---|---|
| `dispatchSerial(event, payload[, timeoutMs[, token]])` | 顺序调用，返回结果列表；带超时/令牌时每 handler 在 DispatchExecutor 执行，超时/取消立即中止 |
| `dispatchParallel(event, payload[, timeoutMs])` | 使用有界线程池并行调用，支持超时取消 |
| `dispatchWaterfall(event, initial[, timeoutMs[, token]])` | 上一 handler 结果作为下一 handler 输入，返回最终结果；支持超时与取消 |
| `dispatchBail(event, payload[, timeoutMs[, token]])` | 第一个非 null 结果即短路返回；支持超时与取消 |

`DispatchExecutor` 使用有界线程池与队列，按 Context 懒加载并在 dispose 时关闭；队列饱和或已关闭时快速失败并抛 `CordisException`；worker 内调用 `close()` 不等待自身，嵌套 `invokeAll()` 内联执行；新增 `invoke(task, timeoutMs, CancelToken)` 支持单任务超时、取消令牌中断与嵌套降级；四种分发模式均隔离并聚合 handler 失败。

事件监听选项 `EventOptions(prepend, global, filter)`：`prepend` 插入同事件监听器头部；`global` 监听器在 `emit`/`emitTyped` 到达 `isolate` 边界后仍向祖先传播，普通监听仍被隔离；`filter` 为 `Predicate<Context>`，以事件发射来源 Context 过滤监听器（可用于按 realm/来源筛选）；`reducers`（dispatch 系列）同样遵循这些过滤。`emitAsync/emitAsyncTyped` 在作用域执行器上并发调用监听器，完成后聚合失败、逐个上报 `Context.onError` 通道并使返回 future 异常完成。`Context` 在 `dispose`/`resetPluginScope` 时清空错误监听器。

### 3.10 配置热重载

- `ConfigReloader` 轮询配置文件内容的 SHA-256 指纹（取前 64 位），指纹与内容来自同一次读取；
- 文件变化时在新代 Context 完整加载，成功后原子切换并回收旧代 Context 与 Resolver；
- 新代失败时保留旧代，记录 `lastError` 并回调 `onError`；
- 加载失败按指数退避（上限 30s）；
- 显式 `close()` 或 root Context dispose 时自动关闭。

增量配置热重载（`IncrementalConfigReloader`）：

- 固定单一作用域与 Resolver，按配置中每个插件节点做 diff（配置节点深拷贝比较，`enabled:false` 视为移除）；
- 未变更插件复用原实例，保留运行状态与 Context 身份；变更插件调用 `replaceOrRollback`；删除/禁用插件 `unload`；新增插件 `register` 后统一 `resolve`；
- YAML 解析、白名单与实例化在变更前预校验，失败不触碰运行状态；变更期失败回滚新插件并恢复旧插件，保留上一版配置；
- 监听方式为 WatchService 文件事件 + 轮询 SHA-256 指纹兜底，失败按指数退避（上限 30s）；
- 与 `ConfigReloader`（整代重建）并存，可按需选择。

### 3.11 插件代码热重载

- `PluginClassLoader`：每个插件版本独立 `URLClassLoader`，父加载器优先以共享内核 API、protobuf/gRPC 契约与 JDK 类；插件实现类从目录或 jar 加载；
- `PluginHotReloader`：监听插件源 classpath 的内容指纹，变化时用新加载器加载类并实例化，再调用 `PluginResolver.replaceOrRollback(...)` 原地替换；加载/应用失败时恢复旧版本继续运行（保留原 Context），记录 `lastError` 并回调 `onError`；
- `add` 可在 `start()` 前后调用（启动后立即加载）；带 `options` 的 `add` 会经 `ConfigSchema` 校验并注入 `ConfigAware`；`addFiltered` 支持文件过滤指纹，多插件共享 classes 目录时互不干扰；
- 卸载插件或 `close()` / root dispose 时关闭旧类加载器，`openLoaderCount()`/`isClosed()` 可诊断且关闭后可被 GC 回收；L4 基准新增 `PluginHotReloader classloader` 场景验证加载器回收；
- 边界：只支持插件实现类按新加载器替换，不支持类结构变更后的原地字节码重定义；插件间共享的契约类型必须位于父加载器，否则会出现类身份不一致。

### 3.12 生命周期状态与事件观测

- `PluginState` 九态：`UNREGISTERED`（未注册）、`PENDING`（待激活）、`VALIDATING`（配置校验中）、`LOADING`（apply/ready 执行中）、`ACTIVE`（已激活）、`UPDATING`（在线更新中）、`UNLOADING`（撤销/释放中）、`FAILED`（激活/替换失败，可重试）、`DISPOSED`（所属根 Context 已释放）；
- 稳定状态由 `stateOf/failureOf/states` 查询；过渡态记录在 Resolver 的 `transitional` 表中，生命周期监听器按 `旧态→过渡态→新稳定态` 收到事件（如 `PENDING→LOADING→ACTIVE`、`ACTIVE→UNLOADING→PENDING`、`ACTIVE→VALIDATING→ACTIVE→UPDATING→ACTIVE`）；替换/重启仍通过 `onReplaced/onRestarted` 观测；
- `LifecycleListener`（`resolver.onLifecycle/offLifecycle`）回调：`onRegistered`、`onStateChanged(from,to)`、`onReplaced(previous,replacement)`、`onUpdated(plugin)`、`onRestarted`、`onUnloaded`、`onError`；
- 状态迁移覆盖注册（UNREGISTERED→PENDING）、激活成功/失败（→LOADING→ACTIVE/FAILED）、依赖消失或回滚（→UNLOADING→PENDING）、卸载（→UNLOADING→UNREGISTERED）、配置校验/更新（VALIDATING/UPDATING）、根释放（DISPOSED）；
- 统一错误通道接收激活/替换/配置校验/更新/卸载失败与监听器自身异常；监听器异常被隔离，不阻断插件状态变更；
- `awaitSettled(name, timeoutMs)` 等待其他线程正在执行的过渡操作释放锁后返回稳定状态（超时抛 `CordisException`）；`snapshot(name)` 返回 `PluginSnapshot(state, plugin, context, failure)`；`restart(name)` 复用 Context 重启插件与下游，或以清除失败原因重试激活。

### 3.13 异步任务、取消与异步 effect

- `Context.executor()`：懒加载 daemon 缓存线程池 `cordis-task-<ctx>-N`，随 dispose/reset 关闭；
- `Context.task(Supplier)`：在作用域线程池执行并跟踪；`taskAsync(Supplier<CompletableFuture>)` 跟踪外部异步任务；
- `Context.cancelToken()`：当前代际 `CancelToken`；`dispose`/`resetPluginScope` 触发取消并换新（reset 后插件获得新令牌）；
- 卸载顺序：先触发取消令牌 → 有界等待活跃任务（`taskTerminationTimeout`，默认 5s）→ 取消剩余任务并 `shutdownNow` 执行器 → 再释放子作用域与 effect，使任务能在清理期间安全使用资源；
- `Context.effectAsync(description, AsyncEffect)`：注册异步 undo，回收时按 LIFO 阻塞等待 `closeAsync()` 完成；`Effect` 同步 `dispose()` 保持 Error 原样穿透；
- `Emitter` 异步事件同样运行在作用域执行器上。

### 3.14 对象级 EventEmitter

- `EventEmitter(owner)`（`Context.emitter()`）：独立的对象级事件表（内部复用 EventBus），与服务/Fiber/组件对象绑定，与 Context 全局事件互不串联；
- `on/onTyped/once/onReduce/onCascade` 重载支持 `Context subscriber`：监听器以 effect 形式挂到订阅者 Context，订阅者 `dispose/reset` 自动注销；`on(event, ...)` 默认绑定 emitter owner；
- 构造时在 owner 注册清理 effect，`owner.dispose` 或 `emitter.close()` 时移除全部监听并关闭发射器（关闭后 emit/on 抛 `CordisException`）；
- `onCascade(event, CascadeHook)` + `cascade(event, payload, terminal)`：监听器接收 `(payload, next)`，`next.get()` 递归进入下一监听器并最终调用 terminal；不调用 next 即短路，重复调用 next 抛 `CordisException`；
- `emit/emitTyped/emitAsync/emitAsyncTyped`（异步并发、逐个上报 owner 错误通道）、`bail/bailAsync`（首个非 null 短路；bailAsync 在 owner executor 上异步执行）；
- 监听器失败仍隔离并聚合抛出/异常完成；`EventOptions.filter` 以显式 source Context 为入参过滤。

### 3.15 类型化访问、反应式注入与 Fork（理念对齐）

| 能力 | 类/API | 语义 |
|---|---|---|
| 类型化服务键 | `ServiceKey<T>` + `Context.provide/resolve/resolveOptional/withdraw(ServiceKey)` | 服务名与期望类型绑定，解析时校验类型 |
| 服务访问器 | `Context.access(...)` → `ServiceRef<T>` | 惰性解析、本地版本号、`onChange` 通知；作为所属 Context 的 effect 自动注销 |
| 反应式注入 | `Context.inject(deps, callback)` → `Injection` | 依赖齐备前 pending；依赖可用性/实例身份变化时先撤销旧子作用域（LIFO effect 全部回收），再以新依赖快照重跑回调；`dispose()` 停止重跑并清理 |
| Fork 句柄 | `Context.fork(plugin)` / `forkAsync(plugin)` → `Fork` | 以唯一 owner（`fork#N`）持有子作用域与 effect，同一插件可多实例；`update` 复用 Context 身份并失败恢复旧实现；`dispose/disposeAsync` 独立释放；父作用域释放级联回收 |
| 异步插件主体 | `Plugin.applyAsync(Context)` | 默认委托 `apply`；可覆盖为异步启动，由 `forkAsync`/`Fork.updateAsync` 驱动 |

- 注入作用域通过 `InjectPolicy.withAdditional` 继承父访问策略并放行自身依赖；
- 注入变化检测基于依赖解析结果的对象身份快照，同实例重复 provide 不触发重跑；
- `Fork` 与 `PluginResolver` 按名管理的直接插件路径并存，后者行为保持兼容。

### 3.16 核心原语与扩展能力

| 分类 | 内容 |
|---|---|
| 核心原语（对齐 Cordis 理念） | `Context`（作用域树 + 事件 + effect）、`EffectStack`、`Plugin` / `PluginResolver`（依赖图 + 响应式激活）、`Fork`、`ServiceKey`/`ServiceRef`、`Injection`、`Plugin.applyAsync` |
| 扩展能力（非 Cordis 原生，按需选用） | 按服务名 realm 隔离、严格重复 provide 策略（`DuplicateServicePolicy.REJECT`）、`group`/`intersect` 标签、九态生命周期观测、`CancelToken`/作用域任务、`DispatchExecutor` 分发超时、对象级 `EventEmitter`、gRPC 契约与传输、YAML 配置与热重载、插件代码热重载 |

扩展能力不改变核心原语的语义；未使用的扩展不引入运行时开销。后续可据使用情况将部分扩展进一步移出内核或降级为可选模块。

## 4. 并发模型

| 组件 | 保护机制 |
|---|---|
| `Context` | `ReentrantLock` 保护 children、生命周期与注册代次；服务表为 `ConcurrentHashMap`，解析无锁读 |
| `EffectStack` | `ReentrantLock`，undo 在锁外执行 |
| `EventBus` | `ConcurrentHashMap` + `CopyOnWriteArrayList` |
| `PluginResolver` | `ReentrantLock` 保护插件状态；服务快照 `volatile`，定位解析无锁读 |
| `DispatchExecutor` | 有界线程池 + 有界队列，关闭与提交竞争统一抛 `CordisException` |

锁顺序：Context 锁 → EffectStack 锁。`effect/on/onReduce/onTyped/once/plugin` 的存活检查与入栈在 Context 锁内完成；`isolate/group` 标记在父锁内发布。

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

- serial / waterfall / bail 默认重载仍在调用线程同步执行且无超时；带 `timeoutMs`/`CancelToken` 的重载经 DispatchExecutor 执行，但 worker 线程内嵌套调用降级为内联执行，无法强制超时（仅检查取消）；
- `ConfigReloader` 为整代重建 + 轮询；`IncrementalConfigReloader` 为按插件 diff + WatchService 事件 + 轮询兜底；
- 热替换仅替换插件实现实例，不支持类结构变更后的原地字节码重定义；增量配置变更期失败的回滚为尽力而为，极端情况下依赖插件可能被重启；
- ServiceListener 随 Context 回收，显式关闭由 Resolver `close()` 负责；
- gRPC 已提供连接池（静态 channel 轮询）、重试、熔断、拦截器、Bearer 鉴权与单调用 deadline；但不提供动态服务发现/负载均衡策略配置；流式调用不启用重试/熔断；
- 服务解析结果在并发撤销与服务重建时可能随时失效，调用方应按短生命周期使用；
- 未声明 `provides` 的插件私有服务不会暴露给 Resolver 定位器（开启 `trackProvidedServices(true)` 后可绕过，此时以运行时注册为准）；
- `trackProvidedServices(true)` 只扩展「定位器可见性 + 可用性传播」，替换/重启的下游依赖层序计算（`affectedDependents`）仍基于声明 `provides`，注入未声明服务的依赖者不会随替换自动重启；
- Java 无 JS Proxy 语法糖（`ctx.foo`），服务访问以显式 `resolve/resolveOptional`、类型化 `ServiceKey` + `ServiceRef` 访问器与反应式 `inject` 子作用域实现；intercept 元数据仍需显式 `resolveIntercept`，未做使用点自动追踪；持有 root 引用的受信任代码仍可绕过 inject 限制；
- 对象级 `EventEmitter` 已独立于 Context 全局事件总线实现，但监听需显式传入/默认绑定 Context（无 JS Proxy 自动 use-site 追踪）；按服务名 realm 与 intercept 元数据已支持，但未实现 JS Proxy 对 `ctx.intercept` 调用点的自动追踪；
- 生命周期为同步模型：过渡态仅在同步调用期间/同线程回调中可观察，无异步 update Promise 链；`Reconfigurable` 原地更新钩子需自保证事务性，否则应返回 false 走 `replaceOrRollback` 重启；生命周期监听器回调在 Resolver 锁内执行，不应执行阻塞操作。

## 7. 构建与测试

```bash
mvn test          # 全模块测试
mvn clean install # 全模块构建并安装制品
mvn -pl cordis-core -am test  # 仅内核
```

测试共 238 个用例，按模块分布（cordis-core 144 / cordis-config 44 / cordis-hmr 6 / cordis-grpc 44）：

| 测试类 | 覆盖范围 |
|---|---|
| `EffectStackTest` / `EffectLifecycleTest` | LIFO、owner 隔离、并发幂等、失败隔离 |
| `ContextTest` / `ContextLifecycleTest` | 服务继承与隔离、事件、ready、unload、dispose 清理 |
| `PluginResolverTest` / `PluginLifecycleTest` / `CoeffectTest` | 拓扑排序、pending、循环检测、级联激活与撤销、回滚、定位器 |
| `PluginReplaceTest` / `ContextPluginReplaceTest` | 组件级热替换、Context 身份保留、下游重启、失败回滚与直连插件替换 |
| `PluginHotReloaderTest` | 插件级 ClassLoader、类变更热重载、失败恢复旧版本、轮询、关闭与类加载器 GC 回收 |
| `ConfigValidationAndUpdateTest` | ConfigSchema 校验/规范化、配置隔离快照、updateConfig 原地更新与失败回滚 |
| `PluginLifecycleEventsTest` | 四态生命周期、状态迁移事件、替换/卸载事件、统一错误通道与监听器异常隔离 |
| `ServiceAccessContractTest` | inject 强制访问约束、自身/派生本地服务放行、替换策略切换、严格重复 provide 与跨插件 provides 冲突 |
| `ServiceFactSourceTest` | trackProvidedServices 开关：未声明 provides 的服务默认不可见，开启后以运行时注册为事实来源并可激活下游 |
| `FiberLifecycleUpdateTest` | 九态生命周期、原地配置更新（Reconfigurable）与回退重启、restart、awaitSettled 等待、PluginSnapshot 与 DISPOSED |
| `EventEmitterTest` | 对象级 emitter 隔离、订阅者生命周期回收、prepend/filter、typed/once、异步 emit/bailAsync、cascade next 链与短路 |
| `RealmAndInterceptTest` | 按服务名 realm 隔离/同 label 共享、匿名 realm、realm 绑定生命周期、严格模式跨 realm、intercept 元数据合并与插件 injectMetadata 优先 |
| `ResolutionOrderTest` | 统一解析入口固定顺序：标签 realm 优先 → 父链本地服务 → ServiceLocator 回退 → isolate 边界 |
| `AsyncEffectAndTaskTest` | 异步 effect 等待/LIFO、作用域 executor、任务取消与有界等待、分发超时与取消 |
| `EventModelEnhancementTest` | prepend/global 事件监听、跨 isolate、emitAsync/emitAsyncTyped、错误通道 |
| `ConcurrencyTest` | 并发 provide/resolve、effect、事件与解析一致性 |
| `ConfigLoadingTest` / `ConfigReloadTest` | YAML 校验与白名单、失败清理、整代热重载代际切换与指纹 |
| `IncrementalConfigReloadTest` | 增量配置 diff、增删禁用、失败回滚、首次加载清理与轮询 |
| `ContractStubTest` / `TransportContractTest` | FQN 契约、动态代理 stub、反射与 varargs、类型化事件、ready |
| `PluginCompositionTest` | YAML 组合插件、ServicePlugin、作用域隔离、once |
| `GrpcTransportTest` / `StreamingGrpcTest` | gRPC unary 与 streaming 端到端、deadline 与传输行为 |
| `GrpcTransportEnhancementTest` | 重试、单调用 deadline、熔断恢复、连接池与 stub 工厂、鉴权头与拦截器 |
| `EventDispatchModesTest` / `DispatchPoolTest` | 四种事件分发模式、线程池、超时与关闭行为 |
| `CoreAlignmentTest` | 类型化服务访问器变化通知、反应式注入重跑与清理、Fork 多实例/更新回滚/异步应用、internal/error 事件冒泡 |
| `ConfigLoaderTest` | 实例级 ConfigLoader 白名单隔离（多实例互不影响、与进程级默认加载器隔离） |
