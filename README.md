# cordis-java

Cordis 的 Java 实现：负责生命周期管理、依赖解析与上下文传播的轻量插件内核。

## 核心原语

| 原语 | 类 | 职责 |
|---|---|---|
| Context | `com.cordis.Context` | 作用域树、服务注册与解析、事件冒泡、副作用归属 |
| Effect | `com.cordis.effect.EffectStack` | 可逆副作用，按 owner 隔离并以 LIFO 顺序撤销 |
| Plugin | `com.cordis.Plugin` / `PluginResolver` | `inject` 声明依赖，`provides` 声明能力，按依赖图激活与撤销 |
| Fork | `com.cordis.Fork` | 按对象身份管理的独立插件生命周期句柄，支持多实例、原地更新、异步应用与独立释放 |
| ServiceKey / ServiceRef | `com.cordis.ServiceKey` / `ServiceRef` | 类型化服务键与惰性访问器，服务替换/撤销时自动通知变化 |
| Injection | `com.cordis.Injection` | 反应式注入作用域：依赖齐备才执行回调，依赖变化时自动撤销旧 effect 并重跑 |

- **时间维**：对环境的修改都注册为可撤销的 effect，`dispose` 时逆序回收。
- **空间维**：Context 树支持父服务继承，`isolate` 可阻断向上查找与事件冒泡，`group` 按标签分组选择子作用域。

## 快速开始

```java
Context root = new Context();

Plugin db = new Plugin() {
    public String name() { return "db"; }
    public List<String> provides() { return List.of("database"); }
    public void apply(Context ctx) {
        ctx.provide("database", "MySQL-Connection");
        ctx.effect("close db", () -> System.out.println("db closed"));
    }
};

Context dbCtx = root.plugin(db);
String conn = dbCtx.resolve("database");

root.unload("db");
```

依赖解析：

```java
new PluginResolver(root)
    .register(cachePlugin)   // inject=["database"], provides=["cache"]
    .register(dbPlugin)      // provides=["database"]
    .resolve();
```

## API 概览

### Context

| 方法 | 说明 |
|---|---|
| `derive(name)` / `isolate(name)` / `group(name, tag)` | 派生子作用域、整子树隔离作用域 / 按标签分组 |
| `isolate(serviceName, realmLabel)` / `isolateService(serviceName)` | 按服务名隔离 realm：仅该服务切换 realm，同 label 的多个作用域共享 realm（跨作用域可见），其它服务/事件保持继承 |
| `intercept(serviceName, metadata)` / `resolveIntercept(serviceName)` | 追加拦截元数据子作用域；沿祖先链合并 Map（非 Map 取最近值），并叠加当前插件 `injectMetadata(serviceName)` |
| 服务注册与解析 | `provide(name, instance)` / `withdraw(name)` | 注册或移除服务；同名重复行为由 `DuplicateServicePolicy` 控制（默认 `REPLACE`，严格模式抛 `DuplicateServiceException`） |
| 服务解析 | `resolve(name)` / `resolveOptional(name)` | 沿父链解析服务；插件作用域受 `inject` 声明约束（未声明抛 `ServiceAccessException`），root/普通派生作用域不受限 |
| `effect(desc, undo)` | 注册可逆副作用 |
| `on(event, handler)` / `once(event, handler)` | 注册事件监听，自动随 Context 回收；支持 `EventOptions`（`prepend`、`global`、`filter` 来源 Context 过滤） |
| `emitter()` / `EventEmitter` | 创建对象级事件发射器（服务/Fiber/组件自身事件），支持 once/typed/prepend/filter/emitAsync/bailAsync/cascade `next` 链，监听随订阅者 Context 自动注销 |
| `onTyped(event, type, handler)` / `emitTyped(event, payload)` | 按消息类型过滤事件 |
| `emit(event, payload)` / `emitAsync(event, payload)` | 同步/异步并发发射事件，沿父链冒泡；`global` 监听可跨 `isolate` 边界，失败走 `onError` 通道 |
| `onReduce` / `dispatchSerial` / `dispatchParallel` / `dispatchWaterfall` / `dispatchBail` | 带返回值的事件分发；serial/waterfall/bail 支持超时与 `CancelToken` 取消 |
| `effect(desc, undo)` / `effectAsync(desc, undo)` | 注册同步/异步可逆副作用，回收时按 LIFO 等待完成 |
| `task(work)` / `taskAsync(work)` / `executor()` / `cancelToken()` | 作用域任务执行与跟踪；dispose/reset 时触发取消、等待活跃任务并有界取消超时任务 |
| `onError(listener)` / `offError(listener)` | Context 级错误监听通道（事件监听器/异步分发失败） |
| `access(ServiceKey)` / `access(name)` | 创建类型化服务访问器 `ServiceRef`，惰性解析并在实例变化时回调 `onChange` |
| `inject(deps, callback)` | 反应式注入子作用域：依赖全部可用时执行回调，任一依赖变化时先按 LIFO 撤销旧作用域再重跑 |
| `fork(plugin)` / `forkAsync(plugin)` | 以独立 `Fork` 句柄加载插件，同一插件可多实例；支持 `Fork.update` / `Fork.dispose` / `disposeAsync` |
| `plugin(plugin)` / `unload(name)` | 加载或卸载插件 |
| `replacePlugin(plugin)` / `replacePlugin(name, plugin)` | 原地替换通过 `plugin(...)` 直接加载的插件，复用其子 Context 身份 |
| `children()` | 当前存活的子作用域快照；`dispose()` 后为空 |
| `dispose()` / `close()` | 级联回收子树 |

### EffectStack

- `push(owner, desc, undo)`：注册 effect；
- `disposeAll()`：按 LIFO 顺序撤销全部 effect；
- `disposeOwner(owner)`：仅撤销指定 owner 的 effect，保留其他 owner 的顺序。

### PluginResolver

- `register(plugin)` / `resolve()`：注册插件，执行环检测、拓扑排序并按需激活；
- `replace(plugin)` / `replace(name, plugin)`：组件级热替换，复用原插件 Context 原地重启被替换插件及其下游依赖者，无关插件不重建；
- `replaceOrRollback(plugin)` / `replaceOrRollback(name, plugin)`：同上，但重启失败时自动在原 Context 恢复旧实现与下游；
- `updateConfig(name, options)`：校验并在线更新单个 `ConfigurablePlugin` 配置；实现 `Reconfigurable` 时支持原地生效（不重启、保留状态），否则回退 `replaceOrRollback` 重启；
- `restart(name)`：重启当前实现（复用 Context 并重启下游）；未激活插件尝试重新激活；
- `stateOf(name)` / `failureOf(name)` / `states()` / `awaitSettled(name, timeoutMs)` / `snapshot(name)`：查询生命周期状态、失败原因、等待过渡态结束与完整快照；
- `onLifecycle(listener)` / `offLifecycle(listener)`：注册生命周期与统一错误通道监听器（registered / stateChanged / replaced / updated / restarted / unloaded / error）；
- `pending()` / `isActivated(name)` / `isRegistered(name)` / `pluginOf(name)` / `contextOf(name)`：查询插件状态；
- `onAvailable` / `onUnavailable`：依赖出现时激活 pending 插件，依赖消失时级联撤销；
- `trackProvidedServices(boolean)`：开启后插件 `ctx.provide` 实际注册的服务（即使未在 `provides()` 声明）也进入定位器与依赖可用性传播，以运行时注册为服务可见性的事实来源；
- `unload(name)`：显式卸载插件，作为终态不再自动复活；
- `close()`：注销 Resolver 在根 Context 上安装的监听器与服务定位器。

## 配置与热加载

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

- `CordisConfigLoader.load(root, path)` 从 YAML 加载插件，只有 `com.cordis` 及通过 `allowPackages(...)` 显式放行的包可被实例化；
- 新代码推荐实例级 `com.cordis.config.ConfigLoader`：每个实例维护独立白名单（`new ConfigLoader().allowPackages(...).load(root, path)`），避免进程级全局可变状态；`CordisConfigLoader` 静态方法保留为进程级默认实例以兼容旧代码；
- 插件可实现 `ConfigSchema`（或在 `Plugin.configSchema()` 返回校验器）在激活前校验并规范化 `options`；失败抛 `ConfigValidationException` 且不触碰运行状态；
- `ConfigurablePlugin`（YAML 加载的插件默认包装实现）支持 `resolver.updateConfig(name, options)` 单插件在线配置更新，经校验后优先通过 `Reconfigurable.onConfigUpdate` 原地生效，返回 false 则回退 `replaceOrRollback` 重启；校验失败不改动状态，应用失败回滚旧实现；
- `ConfigReloader` 轮询配置文件内容的 SHA-256 指纹，变化时在独立的新代 Context 中重建插件，成功后再切换并回收旧代；加载失败时保留旧代配置并回调 `onError`；
- `IncrementalConfigReloader` 在固定作用域内按插件粒度 diff：未变更插件保持运行状态与 Context 身份，变更插件走 `replaceOrRollback`，删除/禁用 unload，新增 register；使用 WatchService 文件事件 + 轮询指纹兜底，失败保留旧配置并回滚半截变更。

```java
IncrementalConfigReloader reloader = new IncrementalConfigReloader(root, Path.of("cordis.yml"), 1000);
reloader.onError(err -> System.err.println("reload failed: " + err));
reloader.start();
// 变更后插件状态与 Context 保留在 reloader.scope() / reloader.resolver()
```

插件代码热重载（独立插件目录或 jar，无需重启 JVM）：

```java
PluginHotReloader hot = new PluginHotReloader(root, resolver, 500);
hot.onError(err -> System.err.println("reload failed: " + err));
hot.add("greeter", "com.example.GreeterPlugin", Path.of("plugins/greeter/classes"));
hot.start();
```

`PluginHotReloader` 监听插件 classpath 内容指纹，变化时用新的 `PluginClassLoader` 重新加载类，再经 `PluginResolver.replaceOrRollback(...)` 原地替换；加载或应用失败时恢复旧版本继续运行并回调 `onError`；关闭或 root dispose 时卸载插件并关闭类加载器（`openLoaderCount()`/`PluginClassLoader.isClosed()` 可诊断，关闭后的类加载器可被 GC 回收）。`add` 可在 `start()` 前或后调用（启动后立即加载）；重载 `add(name, className, options, classpath)` 会经 `ConfigSchema` 校验并注入 `ConfigAware`；`addFiltered(...)` 支持按文件过滤指纹，避免共享 classes 目录中无关文件变化触发全部重载。共享内核与契约类由父加载器提供，不支持修改类结构后的原地字节码重定义。

### 类型化访问、反应式注入与 Fork

```java
ServiceKey<String> db = ServiceKey.of("database", String.class);
root.provide(db, "MySQL-Connection");

ServiceRef<String> ref = root.access(db);
ref.get();                          // 当前实例，不可用时抛 ServiceNotFoundException
ref.onChange(r -> use(r.get()));    // 替换/撤销/重新提供时触发

Injection injection = root.inject(List.of("database"), ctx -> {
    String conn = ctx.resolve("database");
    ctx.effect("session", () -> close(conn)); // 依赖变化时自动撤销并重跑
});

Fork a = root.fork(plugin);         // 独立实例，可同插件多次 fork
Fork b = root.forkAsync(plugin).get(); // applyAsync 完成后可用
b.update(newImpl);                  // 保持 Context 身份，失败自动恢复旧实现
a.dispose();
```

- `ServiceRef` 每次 `get()` 都基于当前作用域重新解析，不持有过期实例；访问器自动挂到创建它的 Context 生命周期；
- `Injection` 在依赖全部可用前保持 pending，依赖缺失时撤销当前作用域，`dispose()` 后停止重跑；
- `Fork` 以唯一 owner 隔离 effect，不依赖插件名唯一性，多个实例互不干扰；父作用域释放时级联回收；
- 插件可覆盖 `Plugin.applyAsync(Context)` 返回 `CompletionStage<Void>`；`forkAsync` 等待完成，失败时自动回收子作用域并异常完成。

### 服务访问契约与严格重复策略

- 插件 `apply(Context ctx)` 中通过 `ctx.resolve` / `ctx.resolveOptional` 解析服务时，目标服务必须在 `Plugin.inject()`（或 YAML `inject`）中声明，否则抛 `ServiceAccessException`；插件自身提供或派生链本地提供的服务可直接访问；
- `root`、`root.derive/isolate/group` 等非插件作用域解析不受 `inject` 限制；插件内部 `ctx.derive` 继承该插件的访问策略；
- 插件替换/回滚/在线配置更新会同步切换为新实现的 `inject` 策略；
- 重复 `provide` 默认沿用替换语义；严格模式通过 `new Context(DuplicateServicePolicy.REJECT)` 或 `root.strictDuplicateProvide(true)` 开启并沿子作用域继承：同 Context 重复 `provide` 抛 `DuplicateServiceException`，Resolver 激活/替换时也会拒绝与其它活跃插件 declared `provides` 冲突的服务名。

### 对象级 EventEmitter

```java
EventEmitter emitter = service.emitter(); // 或 new EventEmitter(ownerCtx) / ctx.emitter()

emitter.on("state", payload -> handle(payload));                       // 绑定 emitter owner 生命周期
emitter.on(subscriberCtx, "state", payload -> ...);                   // 随 subscriberCtx 卸载自动注销
emitter.onTyped("state", MyEvent.class, event -> ...);
emitter.onCascade("request", (payload, next) -> "wrap(" + next.get() + ")");
emitter.emit("state", value);
emitter.emitAsync("state", value);
emitter.bailAsync("query", key).get();
emitter.close(); // 或 owner Context dispose 自动关闭并清理全部监听
```

- 对象级事件与 Context 全局事件总线相互隔离，不向父 Context 冒泡；
- 支持 `prepend`、`once`、类型化事件、`emitAsync/emitAsyncTyped`、`bail/bailAsync`、`cascade`（`next.get()` 进入下一监听器，最终调用 terminal；不调用 next 即短路后续链，重复调用 next 抛 `CordisException`）；
- `EventOptions.filter(Predicate<Context>)` 以事件来源 Context 为入参过滤监听器；`global` 在 Context 全局事件中跨 `isolate` 边界继续向祖先传播。

### 按服务名 realm 隔离与 intercept 元数据

```java
Context blue = root.isolate("database", "blue");
Context bluePeer = root.isolate("database", "blue"); // 同 label 共享 realm
blue.provide("database", "BLUE-DB");
bluePeer.resolve("database"); // BLUE-DB（其它服务仍按父链解析）
root.resolve("database");     // 不受 blue realm 影响

Context shaded = root.intercept("database", Map.of("timeout", 200, "trace", true));
shaded.resolveIntercept("database"); // 合并祖先 intercept 链 + 当前插件 injectMetadata
```

- `isolate(serviceName, realmLabel)` 只隔离指定服务的提供/解析，不阻断其它服务与事件；`label == null` 时每次生成匿名独立 realm；
- 标签 realm 服务存于根 Context 共享注册表：同 label 跨作用域共享、同 realm 重复 `provide` 抛 `DuplicateServiceException`（严格模式不同 realm 的同名插件服务互不冲突）、provider dispose/withdraw 自动移除绑定；
- `intercept(serviceName, metadata)` 返回子作用域不修改父作用域；`resolveIntercept` 对 Map 元数据按根到近日浅合并（非 Map 取最近值），当前插件 `Plugin.injectMetadata(serviceName)` 具有最高优先级；
- 文档与测试计数说明见下方构建测试。

### gRPC 传输增强

`GrpcTransport` 在原有 unary/streaming 基础上支持：

- 单调用 deadline：`Transport.invoke(..., timeoutMs)`（`GrpcTransport` 覆盖默认 deadline）；
- 重试：`withRetry(maxAttempts, backoffMs)`，仅对 `UNAVAILABLE` / `DEADLINE_EXCEEDED` / `RESOURCE_EXHAUSTED` 重试；
- 熔断器：`withCircuitBreaker(failureThreshold, openMs)`（CLOSED → OPEN → HALF_OPEN 探测恢复）；
- 连接池：`plaintextPool(...)` / `securePool(...)` 或多 channel 构造 + `registerStubFactory` / `registerAsyncStubFactory` 轮询与按 channel 缓存 stub；
- 拦截器与鉴权：`withInterceptor(ClientInterceptor...)`、`withBearerToken(token)` / `withAuthToken(supplier)` 自动附加 `Authorization: Bearer ...`。

## 模块结构

仓库为多模块工程，按职责拆分（`cordis-java` 为聚合制品，向下兼容旧依赖）：

| 模块 | 制品 | 内容 |
|---|---|---|
| `cordis-core` | `com.cordis:cordis-core` | 内核：Context / EffectStack / PluginResolver / Fork / ServiceKey / ServiceRef / Injection / 事件与 dispatch |
| `cordis-config` | `com.cordis:cordis-config` | YAML 配置加载与热重载：ConfigLoader / CordisConfigLoader / ConfigReloader / IncrementalConfigReloader |
| `cordis-hmr` | `com.cordis:cordis-hmr` | 插件代码热重载：PluginClassLoader / PluginHotReloader |
| `cordis-grpc` | `com.cordis:cordis-grpc` | 服务契约与 gRPC：ProtoService / StubFactory / GrpcTransport / streaming |
| `cordis-java` | `com.cordis:cordis-java` | 聚合依赖（core + config + hmr + grpc），无自身源码 |

依赖方向：`cordis-core` ← `cordis-config` ← `cordis-hmr`；`cordis-core` ← `cordis-grpc`。内核不依赖 gRPC/protobuf/YAML/热重载。

## 构建与测试

需要 JDK 21 和 Maven 3.9+，也可使用 Maven Wrapper（`./mvnw`）：

```bash
mvn test          # 全模块测试
mvn clean install # 全模块构建并安装制品
```

仅构建/测试单个模块（如内核）：

```bash
mvn -pl cordis-core -am test
```

外部扩展可按需依赖更细粒度的制品（只需内核则依赖 `cordis-core`，需要配置则 `cordis-config` 等）；继续使用 `com.cordis:cordis-java` 也可获得全部能力。

分层 Benchmark（L1 零插件基线 / L2 静态稳态 / L3 热插拔冲击 / L4 插拔疲劳与失败回退）：

```bash
./scripts/run-benchmark.sh
```

说明见 [benchmark/README.md](benchmark/README.md)，本次结果与图表见 [基准报告](docs/evidence/benchmark/REPORT.md)，由 `scripts/render-report.py` 根据 `report.json` 生成。

## 外部扩展与示例

- 外部扩展指南见 [docs/EXTENDING.md](docs/EXTENDING.md)；
- 独立示例工程见 [examples/README.md](examples/README.md)，包含设备存储、遥测、网关与配置组合的参考实现；
- 最小插件模板与测试模板见 [examples/plugin-template/README.md](examples/plugin-template/README.md)；
- 可用性试用任务与记录表见 [docs/USABILITY_TRIAL.md](docs/USABILITY_TRIAL.md)，验证报告见 [docs/USABILITY_REPORT.md](docs/USABILITY_REPORT.md)；
- 一键验证内核、示例与模板：`./scripts/verify-examples.sh`。

更多模块划分、并发模型和边界说明见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 许可证

Apache License 2.0，见 [LICENSE](LICENSE)。
