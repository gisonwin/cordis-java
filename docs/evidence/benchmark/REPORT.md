# cordis-java 分层 Benchmark 报告

| 项 | 内容 |
|---|---|
| 内核版本 | `com.cordis:cordis-java:0.3.0`（JDK 21） |
| 执行时间 | 全层报告 2026-12-22T15:24:07Z；JMH L1 2026-12-22T15:34:33Z |
| 运行方式 | 全层：`LAYER=all THREADS=8 WARMUP=1 MEASURE=2 REPEATS=2 CYCLES=20 JMH_WARMUP=1 JMH_MEASURE=2 JMH_FORKS=1 JMH_THREADS=2 START_GRPC_BACKEND=1 COLLECT_SYSTEM=1 ./scripts/run-benchmark.sh`；JMH L1：`LAYER=jmh ./scripts/run-benchmark.sh`（默认 fork=2、预热 3 轮、测量 5 轮、4 线程，写入 `jmh-l1.json`） |
| 机器 | `gison-ThinkPad`，Intel Core i5-5200U @ 2.20GHz，4 逻辑核，11.4GB 内存，Linux amd64（7.0.0-44-generic） |
| JVM | Oracle HotSpot 21.0.5+9-LTS，`-Xms1g -Xmx1g -XX:MaxMetaspaceSize=512m -XX:+UseG1GC`，G1 收集器 |
| 原始数据 | `report.json`（32 场景）、`jmh-l1.json`、`gc-summary.json`、`system/`；GC 日志 `gc.log` |
| 总耗时 | 126.1s，L4 资源回收校验全部 `[OK]` |

> 结果受单机（4 核、笔记本 CPU、同进程压测）限制，用于各层相对对比与回归，不代表生产环境绝对吞吐。可复现步骤见 `benchmark/README.md`。

## 0. 对外发布级升级

在原有四层框架上补齐了发布级所需的统计严谨性、真实网络视角与系统级观测：

- **L1 JMH**（`jmh-l1.json`，fork=2/预热/Blackhole/99.9% CI）：`resolve` 296.7M±59.9M ops/s、`emitNoHandler` 213.4M±99.6M、`localStubEcho` 213.1M±41.6M、`dispatchSerial` 17.0M±2.4M、`effectPushRemove` 9.7M±0.4M、`deriveDispose` 1.8M±0.06M。![JMH](l1_jmh_throughput.png)
- **L2 多轮重复**：并发阶梯每档 2 轮，输出均值±标准差与 95% CI（见 `report.json` 各 ramp 场景）。
- **L3 毫秒级突发插拔**：50ms 间隔触发 58 次代际切换，HdrHistogram 显示 P9999=11µs、max=2.17ms，稳态 P99 恒为 1µs、0 错误。![突发抖动](l3_hotswap_burst.png)
- **独立进程 gRPC 跨进程视角**：跨进程稳态 443.5 QPS（P99 42.8ms），叠加代际切换 905.4 QPS（P99 24.3ms、0 错误）。![REMOTE](remote_grpc_latency.png)
- **系统级与 GC**：`pidstat` 采集压测 JVM 进程/线程 CPU 与上下文切换至 `system/`；GC 汇总 126 次、总停顿 219.8ms、最大 STW 14.0ms、P99 11.9ms；`directMemoryUsedMb` 纳入指标。
- **长稳与门禁**：`--endurance`（默认 12h）、`CPU_CORES`/`ULIMIT_NOFILE` 隔离、`compare-benchmark.py`（重复场景聚合均值；L1/L2 硬阻断，L3/L4 仅报告）与 `.github/workflows/benchmark.yml` 回归门禁（PR 在同一 Runner 上依次跑 main 基线与当前分支）。

以下 §1–§5 为升级前的基线运行记录（2026-12-22T14:47:40Z，24 场景），结论方向一致。

## 1. L1 零插件基线

不加载任何插件，量出内核原语与 FQN 调用的基础开销，作为上层对照基线。

| 原语 | QPS | P99 ms | P999 ms | 说明 |
|---|---:|---:|---:|---|
| `resolve` | 10,903,283 | 0.0001 | 0.0003 | 无锁服务解析，最快 |
| `emit`（无 handler） | 7,948,850 | 0.0001 | 0.0003 | 事件冒泡 |
| `dispatchSerial(1)` | 6,542,240 | 0.0004 | 0.0016 | 单 handler 串行分发 |
| `local stub echo(64B)` | 4,664,875 | 0.0005 | 0.0029 | 动态代理 + 反射 |
| `effect push+remove` | 3,933,707 | 0.0074 | 0.1359 | 副作用压栈/撤销 |
| `derive+dispose` | 1,361,758 | 0.0620 | 0.7328 | 子 Context 生命周期，最重原语 |
| `grpc unary query(64B)` | 181 | 108.07 | 115.17 | in-process gRPC，含网络栈与序列化，比进程内直调低 4~5 个数量级 |

![L1 吞吐](l1_baseline_qps.png)
![L1 延迟分位](l1_baseline_latency.png)

## 2. L2 静态插件稳态

插件链规模（1/5/20）× payload（64B/10KB）、菱形依赖、并发阶梯与四种事件分发模式。

- **插件规模与 payload 几乎不影响稳态吞吐**：1→20 个插件、64B→10KB 的 QPS 均在 8.1M–9.7M 区间波动，P99 恒为 0.0002ms。说明 `PluginResolver` 拓扑排序与 `Context` 解析的运行时成本与链长解耦，服务解析走无锁快照。
- **并发拐点约 64 线程**（峰值 9.4M QPS）：1→4→16→64 吞吐递增，128 线程回落到 8.7M，长尾 `max` 从 0.07ms 升到 111ms，拐点后吞吐不再增长、延迟抬升。
- **四种事件分发混合** QPS 45.4 万，P99 0.224ms、P999 1.34ms，主要成本在有界线程池调度（`cordis-` 线程 4 个）。

![L2 并发拐点](l2_concurrency_knee.png)
![L2 插件规模](l2_plugin_scale.png)

## 3. L3 高并发动态热插拔冲击（核心）

在 80% 拐点并发下持续压测，周期性触发热插拔，虚线标注每次切换时刻。

| 场景 | QPS | 错误数 | P99 ms | P999 ms | 最大尖刺 ms | 切换次数 |
|---|---:|---:|---:|---:|---:|---:|
| `PluginResolver unload/onAvailable` | 4,749,137 | 63 | 0.0007 | 0.0072 | 5.11 | 4 |
| `ConfigReloader` 代际切换 | 7,866,759 | 1 | 0.0002 | 0.0006 | 1.21 | 4 |

- **稳态 P99 不随插拔劣化**：两类插拔的 P99 均保持在微秒级（0.0002–0.0007ms），说明解析路径的无锁读与 volatile 快照在动态变更下成立。
- **有损来自切换瞬间**：`unload/onAvailable` 在撤销与重激活窗口出现 63 次服务解析失败（`ServiceNotFoundException` 类），最大尖刺 5.1ms；`ConfigReloader` 由于「新代加载成功后再原子切换、旧代后回收」，错误仅 1 次、尖刺 1.2ms，代际切换对在线请求更平滑。
- 切换耗时见下图，秒级 QPS/延迟与错误曲线见抖动图。

![L3 unload 抖动](l3_hotswap_unload.png)
![L3 unload 切换耗时](l3_swap_duration_unload.png)
![L3 代际切换抖动](l3_hotswap_reloader.png)
![L3 代际切换耗时](l3_swap_duration_reloader.png)

## 4. L4 长稳与高频插拔疲劳

两类路径各 20 轮插拔，逐轮记录耗时与资源计数。

| 场景 | 平均耗时 ms | P99 ms | 资源回收 |
|---|---:|---:|---|
| `resolver` 卸载/重载 ×20 | 1.00 | 2.57 | `[OK]` 回到基线 |
| `ConfigReloader` 代际 ×20 | 1.70 | 5.26 | `[OK]` 回到基线 |

`children`、`effects`、`serviceListeners`、`serviceLocators`、`cordis-*` 线程、FD、`ACTIVE_SERVICES` 均回到基线；Metaspace 仅作辅助观察（内核插件由 classpath 反射实例化，不创建 ClassLoader，泄漏判据以 Context/Effect/Listener/线程/FD 为准）。

![L4 resolver 疲劳](l4_fatigue_resolver.png)
![L4 reloader 疲劳](l4_fatigue_reloader.png)

## 5. 结论

1. 内核原语吞吐在百万~千万 QPS 量级，最重的 `derive+dispose` 约 1.36M QPS；gRPC 跨进程调用是主要性能分界（约 181 QPS，P99 108ms，含真实网络栈）。
2. 插件链长度与 payload 对稳态吞吐影响可忽略，运行时成本集中在解析与事件分发路径而非依赖图规模。
3. 动态热插拔下稳态长尾延迟稳定；有损集中在切换窗口，`ConfigReloader` 的「先建新代再原子切换」比直接 `unload/onAvailable` 更平滑（错误 1 vs 63，尖刺 1.2ms vs 5.1ms）。
4. 高频插拔未见 Context/Effect/监听器/线程/FD 泄漏，L4 资源指标全部归零或回到首代基线。
