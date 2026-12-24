# cordis-java

Cordis 的 Java 实现：负责生命周期管理、依赖解析与上下文传播的轻量插件内核。

## 核心原语

| 原语 | 类 | 职责 |
|---|---|---|
| Context | `com.cordis.Context` | 作用域树、服务注册与解析、事件冒泡、副作用归属 |
| Effect | `com.cordis.effect.EffectStack` | 可逆副作用，按 owner 隔离并以 LIFO 顺序撤销 |
| Plugin | `com.cordis.Plugin` / `PluginResolver` | `inject` 声明依赖，`provides` 声明能力，按依赖图激活与撤销 |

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
| `derive(name)` | 派生子作用域 |
| `isolate(name)` / `group(name, tag)` | 隔离作用域 / 按标签分组 |
| `provide(name, instance)` / `withdraw(name)` | 注册或移除服务 |
| `resolve(name)` / `resolveOptional(name)` | 沿父链解析服务 |
| `effect(desc, undo)` | 注册可逆副作用 |
| `on(event, handler)` / `once(event, handler)` | 注册事件监听，自动随 Context 回收 |
| `onTyped(event, type, handler)` / `emitTyped(event, payload)` | 按消息类型过滤事件 |
| `emit(event, payload)` | 发射事件，沿父链冒泡 |
| `plugin(plugin)` / `unload(name)` | 加载或卸载插件 |
| `children()` | 当前存活的子作用域快照；`dispose()` 后为空 |
| `dispose()` / `close()` | 级联回收子树 |

### EffectStack

- `push(owner, desc, undo)`：注册 effect；
- `disposeAll()`：按 LIFO 顺序撤销全部 effect；
- `disposeOwner(owner)`：仅撤销指定 owner 的 effect，保留其他 owner 的顺序。

### PluginResolver

- `register(plugin)` / `resolve()`：注册插件，执行环检测、拓扑排序并按需激活；
- `pending()` / `isActivated(name)` / `contextOf(name)`：查询插件状态；
- `onAvailable` / `onUnavailable`：依赖出现时激活 pending 插件，依赖消失时级联撤销；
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
- `ConfigReloader` 轮询配置文件内容的 SHA-256 指纹，变化时在独立的新代 Context 中重建插件，成功后再切换并回收旧代；
- 加载失败时保留旧代配置，并回调 `onError`。

## 构建与测试

需要 JDK 21 和 Maven 3.9+，也可使用 Maven Wrapper（`./mvnw`）：

```bash
mvn test
mvn clean package
```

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
