# cordis-java 分层 Benchmark 报告

> 本文件由 `scripts/render-report.py` 根据 `report.json`、`jmh-l1.json`、`gc-summary.json` 生成；
> 跑完压测后重新运行脚本更新，不要手改其中的数字。

| 项 | 内容 |
|---|---|
| 内核版本 | `com.cordis:cordis-java:0.3.0`（JDK 21） |
| 数据时间戳 | `2026-12-24T13:46:20.034728687Z` |
| 运行参数 | layer=`all`，threads=`8`，warmup=`1s`，measure=`2s`，repeats=`2`，cycles=`20` |
| 机器 | `gison-ThinkPad`，Intel(R) Core(TM) i5-5200U CPU @ 2.20GHz，4 逻辑核，11657MB 内存，Linux 7.0.0-44-generic amd64 |
| JVM | Java HotSpot(TM) 64-Bit Server VM 21.0.5+9-LTS-239，`21.0.5`，G1 Young Generation, G1 Concurrent GC, G1 Old Generation |
| JVM 参数 | `-Xms1g -Xmx1g -XX:MaxMetaspaceSize=512m -XX:+UseG1GC -Xlog:gc*:file=docs/evidence/benchmark/gc.log:time,level,tags` |
| 原始数据 | `report.json`（28 条记录 / 23 个场景）、`jmh-l1.json`、`gc-summary.json` |
| 总耗时 | 89.8s |

## 0. 测量方法

- 延迟采集：每线程独立 `SingleWriterRecorder`，计数用 `LongAdder`；秒级窗口与全程分布由全部请求汇总。
- 延迟定义：纳秒精度 HdrHistogram；单次耗时取相邻两次完成间隔，闭环下近似补偿 coordinated omission。
- 热插拔时间：L3 切换线程在预热结束后启动，事件秒序号对应秒级采样窗口。
- 资源与回退检查：L4 对比资源基线与 GC 后存活堆，并验证坏配置回退与恢复；失败写入 `violations` 并返回非 0。
- L1 原语由第 1 节 JMH 度量并参与门禁；Harness 侧仅有 in-process gRPC unary 场景。
- 回归门禁：报告内与跨报告均取中位数；强制检查 L2 Harness 与 JMH L1 吞吐，以及 violations、缺失场景和环境信息。

## 1. L1 零插件基线（JMH 微基准）

独立 JVM fork、预热、Blackhole，吞吐为 score ± 99.9% 置信区间；参数：warmup=3 轮、measure=5 轮、forks=2、threads=4。

| 基准 | 吞吐 | 99.9% CI | 单位 |
|---|---|---|---|
| `deriveDispose` | 1,869,113 | ±117,545.1 | ops/s |
| `dispatchSerial` | 11,412,024 | ±1,710,260.6 | ops/s |
| `effectPushRemove` | 9,531,599 | ±477,534.2 | ops/s |
| `emitNoHandler` | 265,065,099 | ±45,217,245.5 | ops/s |
| `localStubEcho` | 18,760,971 | ±3,991,941.5 | ops/s |
| `resolve` | 329,705,848 | ±41,518,568.1 | ops/s |

![l1_jmh_throughput](l1_jmh_throughput.png)

## 2. L1 in-process gRPC（多线程 Harness）

Harness 侧仅包含 in-process `GrpcTransport` unary 场景（不参与门禁）；内核原语见第 1 节 JMH。

| 场景 | QPS | P99 ms | P999 ms | Max ms | 错误 |
|---|---|---|---|---|---|
| `grpc unary query(64B)` | 309 | 59.9327 | 65.7981 | 65.798 | 0 |

![l1_baseline_qps](l1_baseline_qps.png)

![l1_baseline_latency](l1_baseline_latency.png)

## 3. L2 静态插件稳态

### 3.1 插件链长 × payload

`EchoServiceImpl.echo` 将 payload 转成 `char[]` 后新建 `String`，并写入汇点对象，避免 JIT 消除拷贝；链长对比 1 与 20。

| 场景 | QPS | P99 ms | P999 ms | Max ms |
|---|---|---|---|---|
| `chain=1 payload=64B` | 8,047,178 | 0.0009 | 0.0042 | 32.457 |
| `chain=20 payload=64B` | 6,150,742 | 0.0009 | 0.0051 | 57.180 |
| `chain=20 payload=10240B` | 84,209 | 0.0651 | 24.3139 | 76.087 |
| `diamond chain=10 payload=64B` | 6,293,460 | 0.0009 | 0.0062 | 47.940 |

![l2_plugin_scale](l2_plugin_scale.png)

### 3.2 并发阶梯（每档多轮重复，同名记录按中位数聚合）

| 并发线程 | QPS（均值±样本标准差） | P99 中位数 ms | P999 中位数 ms | Max ms |
|---|---|---|---|---|
| 1 | 3,954,084 ± 240,509 | 0.0009 | 0.0041 | 9.585 |
| 4 | 7,473,601 ± 921,495 | 0.0008 | 0.0042 | 22.725 |
| 16 | 7,023,852 ± 253,448 | 0.0008 | 0.0049 | 130.417 |
| 64 | 7,254,967 ± 95,584 | 0.0009 | 0.0049 | 341.574 |
| 128 | 6,925,638 ± 10,258 | 0.0009 | 0.0052 | 587.727 |

![l2_concurrency_knee](l2_concurrency_knee.png)

### 3.3 事件分发模式

| 模式 | QPS | P99 ms | P999 ms | Max ms |
|---|---|---|---|---|
| `dispatch serial` | 4,138,138 | 0.0012 | 0.0110 | 36.045 |
| `dispatch parallel` | 98,337 | 0.8817 | 2.5149 | 11.125 |
| `dispatch waterfall` | 5,290,038 | 0.0009 | 0.0100 | 35.226 |
| `dispatch bail` | 4,805,187 | 0.0009 | 0.0100 | 35.160 |

## 4. L3 高并发动态热插拔冲击

80% 拐点并发下持续压测并周期触发切换，稳态间隔 1s，突发间隔 50ms。切换窗口内解析失败会计入 `errors`。

| 场景 | QPS | 错误 | P99 ms | P999 ms | Max ms | 切换次数 | P9999 µs |
|---|---|---|---|---|---|---|---|
| `L3 resolver unload/onAvailable` | 3,047,496 | 3 | 0.0029 | 0.0134 | 25.084 | 1（成功 1） | 2361.343 |
| `L3 resolver burst hot-swap (50ms interval)` | 2,829,021 | 9131 | 0.0014 | 0.0130 | 21.692 | 38（成功 38） | 3088.383 |
| `L3 ConfigReloader generation switch` | 7,600,455 | 0 | 0.0008 | 0.0040 | 22.118 | 1（成功 1） | 119.999 |
| `L3 burst hot-swap (50ms interval)` | 5,608,111 | 8 | 0.0009 | 0.0055 | 25.297 | 35（成功 35） | 730.623 |

![l3_hotswap_unload](l3_hotswap_unload.png)

![l3_hotswap_resolver_burst](l3_hotswap_resolver_burst.png)

![l3_hotswap_reloader](l3_hotswap_reloader.png)

![l3_hotswap_burst](l3_hotswap_burst.png)

## 5. L4 高频插拔疲劳、失败回退与资源回收

检查 `children`、`effects`、`listeners`、`locators`、`cordis-*` 线程、FD、GC 后存活堆、Metaspace 和 `activeServices` 是否回到基线；失败回退场景验证坏配置重载失败后旧代仍能解析，修复后能切到新代。

| 场景 | 平均耗时 ms | 错误 | P99 ms | 末轮 children/effects/listeners/threads |
|---|---|---|---|---|
| `L4 resolver unload/reload x20` | 1.548 | 0 | 5.0258 | 0/0/0/0 |
| `L4 ConfigReloader generation x20` | 2.026 | 0 | 3.8932 | 1/1/0/1 |
| `L4 ConfigReloader failure fallback x20` | 3.539 | 0 | 8.6180 | 1/1/0/- |

![l4_fatigue_resolver](l4_fatigue_resolver.png)

![l4_fatigue_reloader](l4_fatigue_reloader.png)

![l4_fatigue_fallback](l4_fatigue_fallback.png)

## 6. 独立进程 gRPC 跨进程视角

通过 TCP 连接独立进程的 gRPC 后端，稳态和叠加切换各跑至少 5s，测量前预热 2s。单机回环数据只作参考，不参与失败判定。

| 场景 | QPS | 错误 | P99 ms | P999 ms | Max ms |
|---|---|---|---|---|---|
| `REMOTE grpc unary steady (cross-process)` | 749 | 0 | 31.670 | 54.329 | 58.786 |
| `REMOTE grpc unary + hot-swap` | 1,055 | 0 | 24.822 | 31.572 | 56.033 |

> 注意：叠加切换吞吐（1,055）高于稳态（749）；REMOTE 数据仅作参考。

![remote_grpc_latency](remote_grpc_latency.png)

## 7. GC 停顿汇总

| 指标 | 值 |
|---|---|
| GC 次数 | 166 |
| 总停顿 ms | 1848.097 |
| 平均停顿 ms | 11.133 |
| P99 停顿 ms | 45.735 |
| 最大 STW ms | 77.251 |

## 8. 结论

- L1 in-process gRPC unary：309 ops/s，P99 59.933 ms。
- 64B payload：chain=1 8,047,178 ops/s，chain=20 6,150,742 ops/s（-23.6%）。
- chain=20：64B 6,150,742 ops/s，10240B 84,209 ops/s（73.0x）。
- L2 并发阶梯峰值：`L2 ramp threads=4 chain=10`，8,125,197 ops/s，max 20.054 ms。
- L3 错误数：resolver 路径 3（L3 resolver unload/onAvailable）、9131（L3 resolver burst hot-swap (50ms interval)）；ConfigReloader 路径 0（L3 ConfigReloader generation switch）、8（L3 burst hot-swap (50ms interval)）。
- L4 资源检查全部通过（`violations` 为空）。

### 适用范围与已知限制

- 单机单 JVM 同进程压测（REMOTE 为回环），结果适合做分层对比和回归，不能代表生产环境的绝对吞吐。
- REMOTE 只在一台机器上通过 TCP 回环跑一次，样本量小，受进程调度顺序影响，只作参考，不参与失败判定。
- 延迟是闭环压测下的近似值，不是固定速率开环；跨机网络、与同类框架的对比还需要单独测；ClassLoader 级卸载已由 L4 `PluginHotReloader classloader` 场景及内核单测覆盖。
- REPORT.md 里的数字都来自本次 `report.json`、`jmh-l1.json`、`gc-summary.json`；CI 门禁见 `.github/workflows/benchmark.yml`。
