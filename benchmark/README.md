# cordis-java Benchmark

针对 `cordis-java` 元框架的四层 Benchmark：量化动态插拔插件瞬间的性能抖动与资源回收完整性。
基于 JDK 21、内核制品以及 JMH / HdrHistogram，离线可跑。

## 四层设计

| 层 | 名称 | 内容 |
|---|---|---|
| **L1** | 零插件基线 | 内核原语（resolve/effect/derive/emit/dispatch/stub）由 JMH 在独立 JVM fork 中权威度量并参与门禁；Harness 侧只保留 in-process `GrpcTransport` unary 场景（仅报告） |
| **L2** | 静态插件稳态 | 插件链长（1 与 20）× payload（64B/10KB，payload 实际拷贝；链长差异很小，主要看 payload 拷贝）、菱形依赖、并发阶梯找吞吐拐点（同名重复记录按中位数聚合）、四种事件分发模式单独测量 |
| **L3** | 高并发动态热插拔冲击 | 80% 拐点并发下：`PluginResolver.unload + onAvailable`、`ConfigReloader` 代际切换，两条路径都测稳态 1s 和突发 50ms；输出秒级 QPS/P99/P999/失败率与切换耗时 |
| **L4** | 长稳、失败回退与高频插拔疲劳 | 反复卸载/重载、代际切换、坏配置回退与恢复；校验 `children/effects/listeners/threads/fd/heapAfterGc/activeServices` 是否回到基线 |

## 运行

```bash
# 全层（JMH L1 + 四层压测 + 图表 + GC 汇总；默认 threads=16 warmup=2s measure=5s repeats=3 cycles=100）
./scripts/run-benchmark.sh

# 指定层与参数
LAYER=l3 THREADS=16 WARMUP=2 MEASURE=5 REPEATS=3 ./scripts/run-benchmark.sh

# 真实跨进程 gRPC 视角（自动拉起独立进程 Mock 后端）
START_GRPC_BACKEND=1 ./scripts/run-benchmark.sh

# 系统级采集（pidstat CPU/上下文切换 + 可选 async-profiler 火焰图）
COLLECT_SYSTEM=1 ASYNC_PROFILER_HOME=/path/to/async-profiler ./scripts/run-benchmark.sh

# 环境隔离与长稳（12–24h）
CPU_CORES=0-3 ULIMIT_NOFILE=65535 ENDURANCE=1 ./scripts/run-benchmark.sh

# 回归门禁（与基线报告对比，重复取中位数；L2 Harness 与 JMH 吞吐超阈值会失败：
# QPS 降>15% / P99 升>20% / P999 升>30% / 错误率升>0.5% / JMH 吞吐降>15%，
# violations 和缺失场景也会拦截；L1 Harness gRPC、L3/L4/REMOTE 只报告）
# CI 使用 benchmark/ci-thresholds.json（QPS 降>25% / P99 升>50% / JMH 降>25%，环境不同也失败），
# workflow 交错跑两轮基线和当前分支，再取多轮中位数
BASELINE_REPORT=docs/evidence/benchmark/baseline.json THRESHOLDS=benchmark/ci-thresholds.json \
  BASELINE_JMH_REPORT=docs/evidence/benchmark/jmh-baseline.json ./scripts/run-benchmark.sh
```

压测结束后脚本会用 `report.json`、`jmh-l1.json`、`gc-summary.json` 重新生成同目录的 `REPORT.md`，报告数字均来自上述文件。

`--layer jmh` 单独运行 JMH L1（`jmh-l1.json` 含 score ± 99.9% 置信区间）。JMH 以独立 `java -cp` 启动，保证 fork 子进程 classpath 完整。

命令行参数：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--layer` | `all` | `l1` / `l2` / `l3` / `l4` / `jmh` / `all` |
| `--threads` | `16` | 压测并发线程数（L2 矩阵固定值） |
| `--warmup` | `2` | 预热秒数 |
| `--measure` | `5` | 每场景测量秒数 |
| `--plugins` | `10` | 预留插件规模参数 |
| `--cycles` | `100` | L4 插拔循环次数 |
| `--repeats` | `3` | L2 并发阶梯 / 拐点估算重复轮数（输出均值±标准差） |
| `--endurance` | 关 | L4 长稳模式，按 `endurance.hours`（默认 12h）周期插拔；逐轮写 `report-roundN.json`，最终 `report.json` 保留末轮场景与累计 `violations` |
| `--remote-target` | 无 | 独立进程 gRPC 后端 `host:port`，开启跨进程视角 |
| `--jmh-out` | `docs/evidence/benchmark/jmh-l1.json` | JMH L1 报告路径 |
| `--out` | `docs/evidence/benchmark/report.json` | JSON 报告输出路径 |

## 图表形式（matplotlib）

`benchmark/plot.py` 读取 `report.json` 绘制各层折线/曲线图，输出到报告同目录：

| 图表 | 内容 |
|---|---|
| `l1_baseline_qps.png` / `l1_baseline_latency.png` | L1 Harness gRPC 场景吞吐与 P50/P90/P99/P999 分位曲线 |
| `l2_concurrency_knee.png` | L2 并发阶梯 QPS 与 P99/P999 双轴折线（吞吐拐点，估算值） |
| `l2_plugin_scale.png` | L2 插件链长 × payload 的吞吐与 P99 曲线 |
| `l3_hotswap_unload.png` / `l3_hotswap_reloader.png` | L3 秒级窗口 QPS/P99/P999 曲线、累计错误数，虚线标注每次热插拔时刻 |
| `l3_swap_duration_unload.png` / `l3_swap_duration_reloader.png` | L3 每次切换耗时折线 |
| `l4_fatigue_resolver.png` / `l4_fatigue_reloader.png` / `l4_fatigue_fallback.png` | L4 逐轮插拔耗时与存活资源数（children/effects/listeners/threads）趋势 |
| `l3_hotswap_resolver_burst.png` / `l3_hotswap_burst.png`、`l3_swap_duration_resolver_burst.png` / `l3_swap_duration_burst.png` | L3 突发切换窗口与切换耗时 |
| `l1_jmh_throughput.png` | JMH L1 吞吐与 99.9% 置信区间 |
| `remote_grpc_latency.png` | 独立进程 gRPC 跨进程视角吞吐与延迟 |

`scripts/run-benchmark.sh` 在结束后自动调用 `plot.py`（检测到 matplotlib 时；可用 `PYTHON` 指定解释器，未安装则跳过）。单独出图：

```bash
python3 benchmark/plot.py                    # 默认读 docs/evidence/benchmark/report.json
python3 benchmark/plot.py <报告.json> <输出目录> [jmh-l1.json]
```

依赖安装（系统 Python 若为 PEP 668 托管环境，用 venv）：

```bash
python3 -m venv /tmp/bench-venv && /tmp/bench-venv/bin/pip install matplotlib
PYTHON=/tmp/bench-venv/bin/python ./scripts/run-benchmark.sh
```

## 能力与实现

| 项 | 实现 |
|---|---|
| L1 测量 | JMH（fork 隔离、预热、Blackhole、99.9% 置信区间），`JmhL1.java` |
| 统计 | 延迟按线程分片写 HdrHistogram（`SingleWriterRecorder`），计数用 `LongAdder`；窗口分位用全部样本计算；L2 拐点每档 `--repeats` 轮重复（`Stats.java`） |
| 热插拔冲击 | L3 毫秒级突发插拔（50ms 间隔，resolver 和 ConfigReloader 都覆盖），切换事件时间与秒级窗口对齐，输出 P9999 长尾分位 |
| 失败回退 | 坏配置重载失败后旧代仍可解析、修复后能切换，检查失败会写入 `violations` 并返回非零退出码 |
| 跨进程 gRPC | 独立进程 gRPC Mock 后端 + `GrpcRemoteView`，启动后先预热 2s 再测，支持跨进程/跨机 |
| 系统级指标 | `collect-system-metrics.sh`（pidstat CPU/上下文切换、可选 async-profiler 火焰图）、`parse-gc-log.py`（GC 停顿汇总）、`directMemoryUsedMb` |
| 长稳 | `--endurance`（默认 12h 周期插拔）+ `CPU_CORES`/`ULIMIT_NOFILE` 环境隔离 |
| 门禁 | `compare-benchmark.py` 取中位数对比；强制检查 L2 Harness 与 JMH L1 吞吐、violations、缺失场景和环境信息（L1 Harness gRPC、L3/L4/REMOTE 只报告）；PR 在同 Runner 交错跑两轮 main 基线与当前分支，门禁脚本与阈值优先取 main 分支 |

## 指标

- 吞吐与延迟：`qps`、`p50Ms` / `p90Ms` / `p99Ms` / `p999Ms` / `maxMs`（纳秒精度 HdrHistogram 合并全程/窗口全量样本），以及 `histogram`（含 P9999/总采样数）；延迟在闭环压测下记录，单次耗时包含与上一次操作之间的间隔，近似补偿 coordinated omission；
- 堆外：`directMemoryUsedMb`（Netty/gRPC Direct Memory）；
- 错误率：`errors` / `errorRate`（热插拔窗口内的服务解析失效、超时等）；
- 资源：`heapUsedMb`、`metaspaceUsedMb`、`gcCount` / `gcTimeMs`、`threadCount` / `cordisThreads`、`fdCount`；
- 热插拔：`swaps[].durationMs`（切换耗时）、秒级 `seconds[]` 窗口曲线（QPS/P99/P999/错误数）。

## 泄漏判据说明

`CordisConfigLoader` 从 classpath 反射实例化插件，不创建新 ClassLoader，Metaspace 仅作辅助观察（增长 >64MB 才报警）；L4 另含 `PluginHotReloader classloader` 场景：每轮用新 `PluginClassLoader` 替换插件并检查 `openLoaders` 始终 ≤1、关闭后归零与类加载器可回收，用于覆盖 ClassLoader 级卸载。泄漏判据：

- `Context.children()` 回到基线；
- 根 `EffectStack.size()` 回到基线；
- `serviceListeners` / `serviceLocators` 数量不增长；
- `cordis-*` 线程数不增长；
- FD 数不增长（阈值 +5）；
- GC 后存活堆不增长（阈值 +32MB）；
- 夹具 `ACTIVE_SERVICES` 归零（或与首代基线一致）；
- 坏配置回退和恢复验证全部通过。

L4 对每项检查输出 `[OK] 资源回收干净` 或 `[LEAK?] <明细>`；发现问题时写入报告顶层的 `violations`，压测进程返回 1，门禁也会失败。

## 报告结构

```json
{
  "layer": "all",
  "threads": 16,
  "warmupSec": 2,
  "measureSec": 5,
  "plugins": 10,
  "cycles": 100,
  "repeats": 3,
  "wallMs": 123456,
  "environment": {
    "timestamp": "2026-12-22T...", "hostname": "...", "pid": 12345,
    "jdk": "21.x", "jvmVendor": "...", "jvmName": "...", "jvmVersion": "...",
    "jvmArgs": ["-Xms1g", "-Xmx1g", "-XX:MaxMetaspaceSize=512m", "-XX:+UseG1GC", ...],
    "heapInitMb": 1024, "heapMaxMb": 1024, "gcCollectors": ["G1 Young Generation", ...],
    "os": "Linux", "osVersion": "...", "osArch": "amd64",
    "availableProcessors": 8, "cpuModel": "Intel(R) Core(TM) ...", "totalMemoryMb": 11937
  },
  "violations": [],
  "scenarios": [
    { "label": "L1 resolve", "metrics": { "qps": 0, "p99Ms": 0, "...": 0 }, "series": [] }
  ]
}
```

结果默认归档到 `docs/evidence/benchmark/`。

## 环境锁定建议

- 独立容器/物理机，`taskset -c 0-3` 绑核；
- 固定堆与 Metaspace：`-Xms1g -Xmx1g -XX:MaxMetaspaceSize=512m -XX:+UseG1GC`（见 `scripts/run-benchmark.sh` 的 `JVM_OPTS`）；
- 调大 `ulimit -n`，关闭无关后台进程；
- 剖析：`jcmd <pid> GC.class_histogram`、Async-Profiler 火焰图；
- `scripts/run-benchmark.sh` 会将 GC 日志输出到 `docs/evidence/benchmark/gc.log`（由 `scripts/parse-gc-log.py` 汇总为 `gc-summary.json`）。
