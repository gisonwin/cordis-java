# cordis-java 分层 Benchmark 报告

> 本文件由 `scripts/render-report.py` 根据 `report.json`、`jmh-l1.json`、`gc-summary.json` 生成；
> 跑完压测后重新运行脚本更新，不要手改其中的数字。

| 项 | 内容 |
|---|---|
| 内核版本 | `com.cordis:cordis-java:0.3.0`（JDK 21） |
| 数据时间戳 | `2026-12-24T00:26:12.609262908Z` |
| 运行参数 | layer=`all`，threads=`8`，warmup=`1s`，measure=`2s`，repeats=`2`，cycles=`20` |
| 机器 | `gison-ThinkPad`，Intel(R) Core(TM) i5-5200U CPU @ 2.20GHz，4 逻辑核，11657MB 内存，Linux 7.0.0-44-generic amd64 |
| JVM | Java HotSpot(TM) 64-Bit Server VM 21.0.5+9-LTS-239，`21.0.5`，G1 Young Generation, G1 Concurrent GC, G1 Old Generation |
| JVM 参数 | `-Xms1g -Xmx1g -XX:MaxMetaspaceSize=512m -XX:+UseG1GC -Xlog:gc*:file=docs/evidence/benchmark/gc.log:time,level,tags` |
| 原始数据 | `report.json`（37 条记录 / 32 个场景）、`jmh-l1.json`、`gc-summary.json` |
| 总耗时 | 116.4s |

## 0. 测量方法

- 延迟采集：每个压测线程写自己的 `SingleWriterRecorder`，不做全局同步；吞吐和错误计数用 `LongAdder`。秒级窗口和全程分布都由全部请求汇总，窗口样本不会被截断。
- 延迟定义：`p*` 来自纳秒精度 HdrHistogram（表中按毫秒显示）；单次耗时是「上一次完成到本次完成」，闭环满载时会把 worker 停顿算进去，近似补偿 coordinated omission。
- 热插拔时间：L3 的切换线程在预热结束后启动，切换事件的秒序号和秒级采样窗口对应。
- 资源与回退检查：L4 检查资源和 GC 后存活堆是否回到基线，并验证坏配置重载失败后旧代仍可用、修复后能切到新代。检查不通过时写入 `violations`，压测进程返回非 0，门禁也会失败。
- 回归门禁：`compare-benchmark.py` 先取同一报告内重复的中位数，再取多轮报告的中位数；检查 L1/L2 的 QPS、P99、P999、错误率，以及 JMH L1 吞吐、violations、缺失场景和环境信息。

## 1. L1 零插件基线（JMH 微基准）

独立 JVM fork、预热、Blackhole，吞吐为 score ± 99.9% 置信区间；参数：warmup=3 轮、measure=5 轮、forks=2、threads=4。JMH 是 L1 的权威结果，也参与 CI 门禁。

| 基准 | 吞吐 | 99.9% CI | 单位 |
|---|---|---|---|
| `deriveDispose` | 1,880,307 | ±110,548.9 | ops/s |
| `dispatchSerial` | 14,851,818 | ±2,808,866.0 | ops/s |
| `effectPushRemove` | 9,659,652 | ±453,107.2 | ops/s |
| `emitNoHandler` | 276,899,143 | ±44,357,869.6 | ops/s |
| `localStubEcho` | 22,259,392 | ±4,174,875.1 | ops/s |
| `resolve` | 311,968,046 | ±62,140,749.0 | ops/s |

![JMH](l1_jmh_throughput.png)

## 2. L1 零插件基线（多线程 Harness）

不加载插件，多线程压测内核原语与 LocalTransport/gRPC 基础开销。

| 原语 | QPS | P99 ms | P999 ms | Max ms | 错误 |
|---|---|---|---|---|---|
| `resolve` | 16,644,768 | 0.0004 | 0.0008 | 50.037 | 0 |
| `emit(no handler)` | 19,575,930 | 0.0002 | 0.0005 | 26.624 | 0 |
| `effect push+remove` | 3,381,734 | 0.0039 | 0.1075 | 25.641 | 0 |
| `derive+dispose` | 1,485,927 | 0.0558 | 1.1305 | 28.312 | 0 |
| `local stub echo(64B)` | 3,823,102 | 0.0014 | 0.0108 | 47.612 | 0 |
| `dispatchSerial(1)` | 7,925,524 | 0.0007 | 0.0034 | 40.829 | 0 |
| `grpc unary query(64B)` | 425 | 45.1543 | 67.9608 | 67.961 | 0 |

![L1 吞吐](l1_baseline_qps.png)

![L1 延迟](l1_baseline_latency.png)

## 3. L2 静态插件稳态

### 3.1 插件链规模 × payload

`EchoServiceImpl.echo` 把 payload 转成 `char[]` 再新建 `String`，结果还会写入汇点对象，避免 JIT 只检查长度或者省掉拷贝。

| 场景 | QPS | P99 ms | P999 ms | Max ms |
|---|---|---|---|---|
| `chain=1 payload=64B` | 7,560,116 | 0.0007 | 0.0042 | 43.057 |
| `chain=1 payload=10240B` | 162,422 | 0.0678 | 11.3541 | 86.180 |
| `chain=5 payload=64B` | 6,653,079 | 0.0008 | 0.0048 | 46.137 |
| `chain=5 payload=10240B` | 166,384 | 0.0571 | 11.6818 | 55.083 |
| `chain=20 payload=64B` | 7,076,701 | 0.0008 | 0.0052 | 46.039 |
| `chain=20 payload=10240B` | 168,962 | 0.0604 | 11.2148 | 39.289 |
| `diamond chain=10 payload=64B` | 7,088,891 | 0.0008 | 0.0047 | 50.069 |

![插件规模](l2_plugin_scale.png)

### 3.2 并发阶梯（每档多轮重复）

| 并发线程 | QPS（均值±标准差） | P99 中位数 ms | P999 中位数 ms | Max ms |
|---|---|---|---|---|
| 1 | 3,909,004 ± 132,952 | 0.0007 | 0.0037 | 8.643 |
| 4 | 7,187,270 ± 245,316 | 0.0008 | 0.0044 | 21.201 |
| 16 | 6,535,676 ± 227,640 | 0.0008 | 0.0052 | 134.087 |
| 64 | 6,646,371 ± 725,449 | 0.0009 | 0.0053 | 371.982 |
| 128 | 6,536,700 ± 452,286 | 0.0009 | 0.0053 | 635.437 |

![并发拐点](l2_concurrency_knee.png)

### 3.3 事件分发模式（分别成场景）

| 模式 | QPS | P99 ms | P999 ms | Max ms |
|---|---|---|---|---|
| `dispatch serial` | 4,915,141 | 0.0010 | 0.0103 | 44.040 |
| `dispatch parallel` | 102,097 | 0.9421 | 2.7136 | 9.675 |
| `dispatch waterfall` | 6,141,064 | 0.0008 | 0.0064 | 28.279 |
| `dispatch bail` | 5,793,721 | 0.0008 | 0.0065 | 36.176 |

## 4. L3 高并发动态热插拔冲击

80% 拐点并发下持续压测并周期触发切换，稳态间隔 1s，突发间隔 50ms。切换窗口内解析失败会计入 `errors`。

| 场景 | QPS | 错误 | P99 ms | P999 ms | Max ms | 切换次数 | P9999 µs |
|---|---|---|---|---|---|---|---|
| `L3 resolver unload/onAvailable` | 3,768,147 | 2 | 0.0020 | 0.0117 | 23.953 | 2（成功 2） | 1199.103 |
| `L3 resolver burst hot-swap (50ms interval)` | 4,158,451 | 4190 | 0.0014 | 0.0114 | 17.777 | 39（成功 39） | 820.223 |
| `L3 ConfigReloader generation switch` | 6,849,767 | 0 | 0.0008 | 0.0047 | 14.033 | 2（成功 2） | 206.463 |
| `L3 burst hot-swap (50ms interval)` | 6,523,944 | 12 | 0.0009 | 0.0053 | 18.481 | 37（成功 37） | 260.991 |

![L3 unload](l3_hotswap_unload.png)

![L3 resolver_burst](l3_hotswap_resolver_burst.png)

![L3 reloader](l3_hotswap_reloader.png)

![L3 burst](l3_hotswap_burst.png)

## 5. L4 高频插拔疲劳、失败回退与资源回收

检查 `children`、`effects`、`listeners`、`locators`、`cordis-*` 线程、FD、GC 后存活堆、Metaspace 和 `activeServices` 是否回到基线；失败回退场景验证坏配置重载失败后旧代仍能解析，修复后能切到新代。

| 场景 | 平均耗时 ms | 错误 | P99 ms | 末轮 children/effects/listeners/threads |
|---|---|---|---|---|
| `L4 resolver unload/reload x20` | 0.816 | 0 | 1.6118 | 0/0/0/0 |
| `L4 ConfigReloader generation x20` | 1.331 | 0 | 3.4980 | 1/1/0/1 |
| `L4 ConfigReloader failure fallback x20` | 3.480 | 0 | 6.2341 | 1/1/0/- |

![L4 resolver](l4_fatigue_resolver.png)

![L4 reloader](l4_fatigue_reloader.png)

![L4 fallback](l4_fatigue_fallback.png)

## 6. 独立进程 gRPC 跨进程视角

通过 TCP 连接独立进程的 gRPC 后端，稳态和叠加切换各跑至少 5s，测量前预热 2s。单机回环数据只作参考，不参与失败判定。

| 场景 | QPS | 错误 | P99 ms | P999 ms | Max ms |
|---|---|---|---|---|---|
| `REMOTE grpc unary steady (cross-process)` | 605 | 0 | 41.255 | 53.445 | 58.425 |
| `REMOTE grpc unary + hot-swap` | 1,001 | 0 | 24.855 | 34.701 | 44.171 |

> 注意：叠加切换场景吞吐（1,001）高于稳态（605），可能是预热/JIT 顺序效应或小样本波动，REMOTE 数据只作参考。

![REMOTE](remote_grpc_latency.png)

## 7. GC 停顿汇总

| 指标 | 值 |
|---|---|
| GC 次数 | 1524 |
| 总停顿 ms | 4195.667 |
| 平均停顿 ms | 2.753 |
| P99 停顿 ms | 23.445 |
| 最大 STW ms | 45.034 |

## 8. 结论

- L1 进程内原语 QPS 在 1,485,927 到 19,575,930 之间（最快 `L1 emit(no handler)`，最慢 `L1 derive+dispose`）；gRPC 场景主要耗在网络栈。
- 同样 20 个插件，64B payload 吞吐 7,076,701 ops/s，10KB 降到 168,962 ops/s（约 41.9 倍差距），payload 拷贝对稳态吞吐有明显影响。
- L2 并发阶梯最高吞吐出现在 `L2 ramp threads=4 chain=10`（7,432,586 ops/s，max 19.038 ms）。
- L3 resolver 路径错误数 2（L3 resolver unload/onAvailable）、4190（L3 resolver burst hot-swap (50ms interval)）；ConfigReloader 路径 0（L3 ConfigReloader generation switch）、12（L3 burst hot-swap (50ms interval)）。ConfigReloader 先加载新代再切换，切换窗口内的解析失败比 resolver 直接卸载重载少。
- L4 资源检查全部通过，坏配置回退和恢复验证也都通过（`violations` 为空）。

### 适用范围与已知限制

- 单机单 JVM 同进程压测（REMOTE 为回环），结果适合做分层对比和回归，不能代表生产环境的绝对吞吐。
- REMOTE 只在一台机器上通过 TCP 回环跑一次，样本量小，受进程调度顺序影响，只作参考，不参与失败判定。
- 延迟是闭环压测下的近似值，不是固定速率开环；跨机网络、ClassLoader 级卸载、与同类框架的对比还需要单独测。
- REPORT.md 里的数字都来自本次 `report.json`、`jmh-l1.json`、`gc-summary.json`；CI 门禁见 `.github/workflows/benchmark.yml`。
