# cordis-java 分层 Benchmark 报告

> 本文件由 `scripts/render-report.py` 根据 `report.json`、`jmh-l1.json`、`gc-summary.json` 生成；
> 跑完压测后重新运行脚本更新，不要手改其中的数字。

| 项 | 内容 |
|---|---|
| 内核版本 | `com.cordis:cordis-java:0.3.0`（JDK 21） |
| 数据时间戳 | `2026-12-31T08:11:57.767780Z` |
| 运行参数 | layer=`all`，threads=`8`，warmup=`1s`，measure=`2s`，repeats=`2`，cycles=`20` |
| 机器 | `BJ-A-00625-24`，n/a，16 逻辑核，-1MB 内存，Windows 11 10.0 amd64 |
| JVM | OpenJDK 64-Bit Server VM 21.0.2+13-58，`21.0.2`，G1 Young Generation, G1 Concurrent GC, G1 Old Generation |
| JVM 参数 | `-Xms1g -Xmx1g -XX:MaxMetaspaceSize=512m -XX:+UseG1GC -Dstdout.encoding=UTF-8` |
| 原始数据 | `report.json`（27 条记录 / 22 个场景）、`jmh-l1.json`、`gc-summary.json` |
| 总耗时 | 72.3s |

## 0. 测量方法

- 延迟采集：每线程独立 `SingleWriterRecorder`，计数用 `LongAdder`；秒级窗口与全程分布由全部请求汇总。
- 延迟定义：纳秒精度 HdrHistogram；单次耗时取相邻两次完成间隔，闭环下近似补偿 coordinated omission。
- 热插拔时间：L3 切换线程在预热结束后启动，事件秒序号对应秒级采样窗口。
- 资源与回退检查：L4 对比资源基线与 GC 后存活堆，并验证坏配置回退与恢复；失败写入 `violations` 并返回非 0。
- L1 原语由第 1 节 JMH 度量并参与门禁；Harness 侧仅有 in-process gRPC unary 场景。
- 回归门禁：报告内与跨报告均取中位数；强制检查 L2 Harness 与 JMH L1 吞吐，以及 violations、缺失场景和环境信息。

## 1. L1 零插件基线（JMH 微基准）

独立 JVM fork、预热、Blackhole，吞吐为 score ± 99.9% 置信区间；参数：warmup=1 轮、measure=1 轮、forks=1、threads=4。

| 基准 | 吞吐 | 99.9% CI | 单位 |
|---|---|---|---|
| `deriveDispose` | 2,720,848 | n/a | ops/s |
| `dispatchSerial` | 46,092,449 | n/a | ops/s |
| `effectPushRemove` | 20,680,323 | n/a | ops/s |
| `emitNoHandler` | 723,577,446 | n/a | ops/s |
| `localStubEcho` | 93,648,554 | n/a | ops/s |
| `resolve` | 863,329,226 | n/a | ops/s |

![l1_jmh_throughput](l1_jmh_throughput.png)

## 2. L1 in-process gRPC（多线程 Harness）

Harness 侧仅包含 in-process `GrpcTransport` unary 场景（不参与门禁）；内核原语见第 1 节 JMH。

| 场景 | QPS | P99 ms | P999 ms | Max ms | 错误 |
|---|---|---|---|---|---|
| `grpc unary query(64B)` | 1,735 | 30.9821 | 46.0718 | 46.400 | 0 |

![l1_baseline_qps](l1_baseline_qps.png)

![l1_baseline_latency](l1_baseline_latency.png)

## 3. L2 静态插件稳态

### 3.1 插件链长 × payload

`EchoServiceImpl.echo` 将 payload 转成 `char[]` 后新建 `String`，并写入汇点对象，避免 JIT 消除拷贝；链长对比 1 与 20。

| 场景 | QPS | P99 ms | P999 ms | Max ms |
|---|---|---|---|---|
| `chain=1 payload=64B` | 43,143,806 | 0.0004 | 0.0013 | 3.377 |
| `chain=20 payload=64B` | 41,644,032 | 0.0004 | 0.0013 | 13.885 |
| `chain=20 payload=10240B` | 732,782 | 0.0396 | 0.4145 | 20.873 |
| `diamond chain=10 payload=64B` | 36,832,609 | 0.0003 | 0.0014 | 11.592 |

![l2_plugin_scale](l2_plugin_scale.png)

### 3.2 并发阶梯（每档多轮重复，同名记录按中位数聚合）

| 并发线程 | QPS（均值±样本标准差） | P99 中位数 ms | P999 中位数 ms | Max ms |
|---|---|---|---|---|
| 1 | 10,135,853 ± 535,720 | 0.0002 | 0.0006 | 2.433 |
| 4 | 29,797,566 ± 320,578 | 0.0002 | 0.0009 | 2.939 |
| 16 | 53,802,762 ± 1,265,317 | 0.0005 | 0.0019 | 46.760 |
| 64 | 50,580,896 ± 1,482,888 | 0.0005 | 0.0019 | 457.966 |
| 128 | 48,452,025 ± 689,091 | 0.0005 | 0.0018 | 1587.544 |

![l2_concurrency_knee](l2_concurrency_knee.png)

### 3.3 事件分发模式

| 模式 | QPS | P99 ms | P999 ms | Max ms |
|---|---|---|---|---|
| `dispatch serial` | 20,980,736 | 0.0005 | 0.0060 | 4.342 |
| `dispatch parallel` | 242,422 | 0.2267 | 0.4616 | 2.410 |
| `dispatch waterfall` | 27,120,668 | 0.0005 | 0.0023 | 3.733 |
| `dispatch bail` | 27,997,226 | 0.0004 | 0.0019 | 3.099 |

## 4. L3 高并发动态热插拔冲击

80% 拐点并发下持续压测并周期触发切换，稳态间隔 1s，突发间隔 50ms。切换窗口内解析失败会计入 `errors`。

| 场景 | QPS | 错误 | P99 ms | P999 ms | Max ms | 切换次数 | P9999 µs |
|---|---|---|---|---|---|---|---|
| `L3 resolver unload/onAvailable` | 32,018,489 | 13 | 0.0007 | 0.0044 | 21.512 | 1（成功 1） | 94.719 |
| `L3 resolver burst hot-swap (50ms interval)` | 28,693,266 | 48050 | 0.0009 | 0.0075 | 22.856 | 32（成功 32） | 101.631 |
| `L3 ConfigReloader generation switch` | 50,634,860 | 0 | 0.0005 | 0.0023 | 9.322 | 1（成功 0） | 46.815 |
| `L3 burst hot-swap (50ms interval)` | 50,323,906 | 1 | 0.0006 | 0.0028 | 12.632 | 31（成功 31） | 45.919 |

![l3_hotswap_unload](l3_hotswap_unload.png)

![l3_hotswap_resolver_burst](l3_hotswap_resolver_burst.png)

![l3_hotswap_reloader](l3_hotswap_reloader.png)

![l3_hotswap_burst](l3_hotswap_burst.png)

## 5. L4 高频插拔疲劳、失败回退与资源回收

检查 `children`、`effects`、`listeners`、`locators`、`cordis-*` 线程、FD、GC 后存活堆、Metaspace 和 `activeServices` 是否回到基线；失败回退场景验证坏配置重载失败后旧代仍能解析，修复后能切到新代。

| 场景 | 平均耗时 ms | 错误 | P99 ms | 末轮 children/effects/listeners/threads |
|---|---|---|---|---|
| `L4 resolver unload/reload x20` | 0.396 | 0 | 1.4551 | 0/0/0/0 |
| `L4 ConfigReloader generation x20` | 2.869 | 0 | 3.9281 | 1/1/0/1 |
| `L4 ConfigReloader failure fallback x20` | 5.308 | 0 | 7.4015 | 1/1/0/- |
| `L4 PluginHotReloader classloader x20` | 10.172 | 0 | 14.3524 | 1/2/-/1 |

![l4_fatigue_resolver](l4_fatigue_resolver.png)

![l4_fatigue_reloader](l4_fatigue_reloader.png)

![l4_fatigue_fallback](l4_fatigue_fallback.png)

## 7. GC 停顿汇总

| 指标 | 值 |
|---|---|
| GC 次数 | 166 |
| 总停顿 ms | 1848.097 |
| 平均停顿 ms | 11.133 |
| P99 停顿 ms | 45.735 |
| 最大 STW ms | 77.251 |

## 8. 结论

- L1 in-process gRPC unary：1,735 ops/s，P99 30.982 ms。
- 64B payload：chain=1 43,143,806 ops/s，chain=20 41,644,032 ops/s（-3.5%）。
- chain=20：64B 41,644,032 ops/s，10240B 732,782 ops/s（56.8x）。
- L2 并发阶梯峰值：`L2 ramp threads=16 chain=10`，54,697,476 ops/s，max 32.326 ms。
- L3 错误数：resolver 路径 13（L3 resolver unload/onAvailable）、48050（L3 resolver burst hot-swap (50ms interval)）；ConfigReloader 路径 0（L3 ConfigReloader generation switch）、1（L3 burst hot-swap (50ms interval)）。
- L4 资源检查全部通过（`violations` 为空）。

### 适用范围与已知限制

- 单机单 JVM 同进程压测（REMOTE 为回环），结果适合做分层对比和回归，不能代表生产环境的绝对吞吐。
- REMOTE 只在一台机器上通过 TCP 回环跑一次，样本量小，受进程调度顺序影响，只作参考，不参与失败判定。
- 延迟是闭环压测下的近似值，不是固定速率开环；跨机网络、ClassLoader 级卸载、与同类框架的对比还需要单独测。
- REPORT.md 里的数字都来自本次 `report.json`、`jmh-l1.json`、`gc-summary.json`；CI 门禁见 `.github/workflows/benchmark.yml`。
