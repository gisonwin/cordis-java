#!/usr/bin/env python3
"""根据 report.json、jmh-l1.json、gc-summary.json 生成 REPORT.md。

用法：
    python3 scripts/render-report.py [报告目录]

默认目录为 docs/evidence/benchmark。报告里的数字都取自这三个文件，跑完压测后重新运行即可。
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path


def load(path: Path, default=None):
    if not path.exists():
        return default
    return json.loads(path.read_text(encoding="utf-8"))


def fmt_qps(v: float) -> str:
    return f"{v:,.0f}"


def table(headers: list[str], rows: list[list[str]]) -> list[str]:
    lines = ["| " + " | ".join(headers) + " |",
             "|" + "|".join(["---"] * len(headers)) + "|"]
    for row in rows:
        lines.append("| " + " | ".join(row) + " |")
    return lines


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    out_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else root / "docs/evidence/benchmark"
    report = load(out_dir / "report.json")
    if report is None:
        raise SystemExit(f"缺少报告: {out_dir / 'report.json'}")
    jmh = load(out_dir / "jmh-l1.json")
    gc = load(out_dir / "gc-summary.json")
    env = report.get("environment", {})
    scenarios = report.get("scenarios", [])
    violations = report.get("violations", []) or []
    labels = [s["label"] for s in scenarios]

    version = "unknown"
    pom = root / "pom.xml"
    if pom.exists():
        import re
        m = re.search(r"<version>([^<]+)</version>", pom.read_text(encoding="utf-8"))
        if m:
            version = m.group(1)

    def find(prefix: str) -> list[dict]:
        return [s for s in scenarios if s["label"].startswith(prefix)]

    md: list[str] = []
    md.append("# cordis-java 分层 Benchmark 报告")
    md.append("")
    md.append("> 本文件由 `scripts/render-report.py` 根据 `report.json`、`jmh-l1.json`、`gc-summary.json` 生成；")
    md.append("> 跑完压测后重新运行脚本更新，不要手改其中的数字。")
    md.append("")
    md.extend(table(["项", "内容"], [
        ["内核版本", f"`com.cordis:cordis-java:{version}`（JDK 21）"],
        ["数据时间戳", f"`{env.get('timestamp', 'n/a')}`"],
        ["运行参数", f"layer=`{report.get('layer')}`，threads=`{report.get('threads')}`，"
                     f"warmup=`{report.get('warmupSec')}s`，measure=`{report.get('measureSec')}s`，"
                     f"repeats=`{report.get('repeats')}`，cycles=`{report.get('cycles')}`"],
        ["机器", f"`{env.get('hostname', 'n/a')}`，{env.get('cpuModel', 'n/a')}，"
                f"{env.get('availableProcessors', '?')} 逻辑核，{env.get('totalMemoryMb', '?')}MB 内存，"
                f"{env.get('os', '?')} {env.get('osVersion', '')} {env.get('osArch', '')}"],
        ["JVM", f"{env.get('jvmName', '')} {env.get('jvmVersion', '')}，`{env.get('jdk', '')}`，"
               f"{', '.join(env.get('gcCollectors', []))}"],
        ["JVM 参数", f"`{' '.join(env.get('jvmArgs', []))}`"],
        ["原始数据", f"`report.json`（{len(scenarios)} 条记录 / {len(set(labels))} 个场景）、"
                    f"`jmh-l1.json`、`gc-summary.json`"],
        ["总耗时", f"{report.get('wallMs', 0) / 1000:.1f}s"],
    ]))
    md.append("")
    md.append("## 0. 测量方法")
    md.append("")
    md.append("- 延迟采集：每个压测线程写自己的 `SingleWriterRecorder`，不做全局同步；吞吐和错误计数用 `LongAdder`。"
              "秒级窗口和全程分布都由全部请求汇总，窗口样本不会被截断。")
    md.append("- 延迟定义：`p*` 来自纳秒精度 HdrHistogram（表中按毫秒显示）；单次耗时是「上一次完成到本次完成」，"
              "闭环满载时会把 worker 停顿算进去，近似补偿 coordinated omission。")
    md.append("- 热插拔时间：L3 的切换线程在预热结束后启动，切换事件的秒序号和秒级采样窗口对应。")
    md.append("- 资源与回退检查：L4 检查资源和 GC 后存活堆是否回到基线，并验证坏配置重载失败后旧代仍可用、修复后能切到新代。"
              "检查不通过时写入 `violations`，压测进程返回非 0，门禁也会失败。")
    md.append("- 回归门禁：`compare-benchmark.py` 先取同一报告内重复的中位数，再取多轮报告的中位数；"
              "检查 L1/L2 的 QPS、P99、P999、错误率，以及 JMH L1 吞吐、violations、缺失场景和环境信息。")
    md.append("")
    if violations:
        md.append("### 检查失败项")
        md.append("")
        for v in violations:
            md.append(f"- `{v}`")
        md.append("")

    # JMH
    if jmh and jmh.get("benchmarks"):
        md.append("## 1. L1 零插件基线（JMH 微基准）")
        md.append("")
        jp = jmh.get("params", {})
        md.append(f"独立 JVM fork、预热、Blackhole，吞吐为 score ± 99.9% 置信区间；"
                  f"参数：warmup={jp.get('warmupIterations', '?')} 轮、measure={jp.get('measurementIterations', '?')} 轮、"
                  f"forks={jp.get('forks', '?')}、threads={jp.get('threads', '?')}。JMH 是 L1 的权威结果，也参与 CI 门禁。")
        md.append("")
        rows = []
        for b in jmh["benchmarks"]:
            name = b["name"].split(".")[-1]
            err = "n/a" if b.get("error") is None else f"±{b['error']:,.1f}"
            rows.append([f"`{name}`", fmt_qps(b["score"]), err, b.get("unit", "ops/s")])
        md.extend(table(["基准", "吞吐", "99.9% CI", "单位"], rows))
        md.append("")
        md.append("![JMH](l1_jmh_throughput.png)")
        md.append("")

    # L1 harness
    l1 = [s for s in find("L1 ")]
    if l1:
        md.append("## 2. L1 零插件基线（多线程 Harness）")
        md.append("")
        md.append("不加载插件，多线程压测内核原语与 LocalTransport/gRPC 基础开销。")
        md.append("")
        rows = []
        for s in l1:
            m = s["metrics"]
            rows.append([f"`{s['label'].replace('L1 ', '')}`", fmt_qps(m["qps"]),
                         f"{m['p99Ms']:.4f}", f"{m['p999Ms']:.4f}", f"{m['maxMs']:.3f}",
                         f"{m['errors']}"])
        md.extend(table(["原语", "QPS", "P99 ms", "P999 ms", "Max ms", "错误"], rows))
        md.append("")
        md.append("![L1 吞吐](l1_baseline_qps.png)")
        md.append("")
        md.append("![L1 延迟](l1_baseline_latency.png)")
        md.append("")

    # L2
    l2_matrix = [s for s in scenarios if "L2 chain=" in s["label"] and "payload=" in s["label"]]
    l2_diamond = [s for s in scenarios if s["label"].startswith("L2 diamond")]
    l2_ramp = [s for s in scenarios if "ramp threads=" in s["label"]]
    l2_dispatch = [s for s in scenarios if s["label"].startswith("L2 dispatch")]
    if l2_matrix or l2_ramp or l2_dispatch:
        md.append("## 3. L2 静态插件稳态")
        md.append("")
        if l2_matrix:
            md.append("### 3.1 插件链规模 × payload")
            md.append("")
            md.append("`EchoServiceImpl.echo` 把 payload 转成 `char[]` 再新建 `String`，结果还会写入汇点对象，"
                      "避免 JIT 只检查长度或者省掉拷贝。")
            md.append("")
            rows = []
            for s in l2_matrix + l2_diamond:
                m = s["metrics"]
                rows.append([f"`{s['label'].replace('L2 ', '')}`", fmt_qps(m["qps"]),
                             f"{m['p99Ms']:.4f}", f"{m['p999Ms']:.4f}", f"{m['maxMs']:.3f}"])
            md.extend(table(["场景", "QPS", "P99 ms", "P999 ms", "Max ms"], rows))
            md.append("")
            md.append("![插件规模](l2_plugin_scale.png)")
            md.append("")
        if l2_ramp:
            md.append("### 3.2 并发阶梯（每档多轮重复）")
            md.append("")
            groups: dict[int, list[dict]] = {}
            for s in l2_ramp:
                t = int(s["label"].split("ramp threads=")[1].split()[0])
                groups.setdefault(t, []).append(s["metrics"])
            rows = []
            for t in sorted(groups):
                ms = groups[t]
                qps = [m["qps"] for m in ms]
                p99 = [m["p99Ms"] for m in ms]
                p999 = [m["p999Ms"] for m in ms]
                rows.append([str(t), f"{statistics.mean(qps):,.0f} ± {statistics.pstdev(qps):,.0f}"
                                if len(qps) > 1 else fmt_qps(qps[0]),
                             f"{statistics.median(p99):.4f}",
                             f"{statistics.median(p999):.4f}",
                             f"{max(m['maxMs'] for m in ms):.3f}"])
            md.extend(table(["并发线程", "QPS（均值±标准差）", "P99 中位数 ms", "P999 中位数 ms", "Max ms"], rows))
            md.append("")
            md.append("![并发拐点](l2_concurrency_knee.png)")
            md.append("")
        if l2_dispatch:
            md.append("### 3.3 事件分发模式（分别成场景）")
            md.append("")
            rows = []
            for s in l2_dispatch:
                m = s["metrics"]
                rows.append([f"`{s['label'].replace('L2 ', '')}`", fmt_qps(m["qps"]),
                             f"{m['p99Ms']:.4f}", f"{m['p999Ms']:.4f}", f"{m['maxMs']:.3f}"])
            md.extend(table(["模式", "QPS", "P99 ms", "P999 ms", "Max ms"], rows))
            md.append("")

    # L3
    l3 = [s for s in scenarios if s["label"].startswith("L3 ")]
    if l3:
        md.append("## 4. L3 高并发动态热插拔冲击")
        md.append("")
        md.append("80% 拐点并发下持续压测并周期触发切换，稳态间隔 1s，突发间隔 50ms。切换窗口内解析失败会计入 `errors`。")
        md.append("")
        rows = []
        for s in l3:
            m = s["metrics"]
            swaps = []
            if isinstance(s.get("series"), dict):
                swaps = s["series"].get("swaps", [])
            ok_swaps = sum(1 for sw in swaps if sw.get("ok"))
            hist = m.get("histogram", {}) or {}
            rows.append([f"`{s['label']}`", fmt_qps(m["qps"]), str(m["errors"]),
                         f"{m['p99Ms']:.4f}", f"{m['p999Ms']:.4f}", f"{m['maxMs']:.3f}",
                         f"{len(swaps)}（成功 {ok_swaps}）",
                         f"{hist.get('p9999Us', 'n/a')}"])
        md.extend(table(["场景", "QPS", "错误", "P99 ms", "P999 ms", "Max ms", "切换次数", "P9999 µs"], rows))
        md.append("")
        for slug in ["unload", "resolver_burst", "reloader", "burst"]:
            p = out_dir / f"l3_hotswap_{slug}.png"
            if p.exists():
                md.append(f"![L3 {slug}]({p.name})")
                md.append("")

    # L4
    l4 = [s for s in scenarios if s["label"].startswith("L4 ")]
    if l4:
        md.append("## 5. L4 高频插拔疲劳、失败回退与资源回收")
        md.append("")
        md.append("检查 `children`、`effects`、`listeners`、`locators`、`cordis-*` 线程、FD、GC 后存活堆、Metaspace 和 `activeServices` 是否回到基线；"
                  "失败回退场景验证坏配置重载失败后旧代仍能解析，修复后能切到新代。")
        md.append("")
        rows = []
        for s in l4:
            m = s["metrics"]
            cycles = []
            if isinstance(s.get("series"), dict):
                cycles = s["series"].get("cycles", [])
            last = cycles[-1] if cycles else {}
            rows.append([f"`{s['label']}`", f"{m['meanMs']:.3f}", str(m["errors"]),
                         f"{m['p99Ms']:.4f}",
                         f"{last.get('children', '-')}/{last.get('effects', '-')}/"
                         f"{last.get('listeners', '-')}/{last.get('cordisThreads', '-')}"])
        md.extend(table(["场景", "平均耗时 ms", "错误", "P99 ms", "末轮 children/effects/listeners/threads"], rows))
        md.append("")
        for slug in ["resolver", "reloader", "fallback"]:
            p = out_dir / f"l4_fatigue_{slug}.png"
            if p.exists():
                md.append(f"![L4 {slug}]({p.name})")
                md.append("")

    # Remote
    remote = [s for s in scenarios if s["label"].startswith("REMOTE ")]
    if remote:
        md.append("## 6. 独立进程 gRPC 跨进程视角")
        md.append("")
        md.append("通过 TCP 连接独立进程的 gRPC 后端，稳态和叠加切换各跑至少 5s，测量前预热 2s。"
                  "单机回环数据只作参考，不参与失败判定。")
        md.append("")
        rows = []
        for s in remote:
            m = s["metrics"]
            rows.append([f"`{s['label']}`", fmt_qps(m["qps"]), str(m["errors"]),
                         f"{m['p99Ms']:.3f}", f"{m['p999Ms']:.3f}", f"{m['maxMs']:.3f}"])
        md.extend(table(["场景", "QPS", "错误", "P99 ms", "P999 ms", "Max ms"], rows))
        md.append("")
        if len(remote) >= 2:
            steady_q = next((s["metrics"]["qps"] for s in remote if "steady" in s["label"]), 0)
            swap_q = next((s["metrics"]["qps"] for s in remote if "hot-swap" in s["label"]), 0)
            if steady_q > 0 and swap_q > steady_q * 1.2:
                md.append(f"> 注意：叠加切换场景吞吐（{fmt_qps(swap_q)}）高于稳态（{fmt_qps(steady_q)}），"
                          f"可能是预热/JIT 顺序效应或小样本波动，REMOTE 数据只作参考。")
                md.append("")
        md.append("![REMOTE](remote_grpc_latency.png)")
        md.append("")

    if gc:
        md.append("## 7. GC 停顿汇总")
        md.append("")
        md.extend(table(["指标", "值"], [
            ["GC 次数", str(gc.get("gcEvents"))],
            ["总停顿 ms", str(gc.get("totalPauseMs"))],
            ["平均停顿 ms", str(gc.get("avgPauseMs"))],
            ["P99 停顿 ms", str(gc.get("p99PauseMs"))],
            ["最大 STW ms", str(gc.get("maxPauseMs"))],
        ]))
        md.append("")

    # 结论（由数据直接得到）
    md.append("## 8. 结论")
    md.append("")
    conclusions: list[str] = []
    if l1:
        non_grpc = [s for s in l1 if "grpc" not in s["label"]]
        if non_grpc:
            lo = min(non_grpc, key=lambda s: s["metrics"]["qps"])
            hi = max(non_grpc, key=lambda s: s["metrics"]["qps"])
            conclusions.append(f"L1 进程内原语 QPS 在 {fmt_qps(lo['metrics']['qps'])} 到 {fmt_qps(hi['metrics']['qps'])} 之间"
                               f"（最快 `{hi['label']}`，最慢 `{lo['label']}`）；gRPC 场景主要耗在网络栈。")
    if l2_matrix:
        by_size: dict[tuple[int, str], float] = {}
        for s in l2_matrix:
            name = s["label"]
            size = int(name.split("chain=")[1].split()[0])
            payload = name.split("payload=")[1]
            by_size[(size, payload)] = s["metrics"]["qps"]
        if (20, "64B") in by_size and (20, "10240B") in by_size:
            q64, q10 = by_size[(20, "64B")], by_size[(20, "10240B")]
            ratio = q64 / q10 if q10 > 0 else 0
            conclusions.append(f"同样 20 个插件，64B payload 吞吐 {fmt_qps(q64)} ops/s，10KB 降到 {fmt_qps(q10)} ops/s"
                               f"（约 {ratio:.1f} 倍差距），payload 拷贝对稳态吞吐有明显影响。")
    if l2_ramp:
        peak = max(l2_ramp, key=lambda s: s["metrics"]["qps"])
        conclusions.append(f"L2 并发阶梯最高吞吐出现在 `{peak['label']}`（{fmt_qps(peak['metrics']['qps'])} ops/s，"
                           f"max {peak['metrics']['maxMs']:.3f} ms）。")
    if l3:
        resolver_errs = [s for s in l3 if s["label"].startswith("L3 resolver")]
        reloader_errs = [s for s in l3 if not s["label"].startswith("L3 resolver")]
        if resolver_errs and reloader_errs:
            res_err = sum(s["metrics"]["errors"] for s in resolver_errs)
            rel_err = sum(s["metrics"]["errors"] for s in reloader_errs)
            msg = ("L3 resolver 路径错误数 "
                   + "、".join(f"{s['metrics']['errors']}（{s['label']}）" for s in resolver_errs)
                   + "；ConfigReloader 路径 "
                   + "、".join(f"{s['metrics']['errors']}（{s['label']}）" for s in reloader_errs) + "。")
            if rel_err < res_err:
                msg += "ConfigReloader 先加载新代再切换，切换窗口内的解析失败比 resolver 直接卸载重载少。"
            conclusions.append(msg)
    if l4:
        if not violations:
            conclusions.append("L4 资源检查全部通过，坏配置回退和恢复验证也都通过（`violations` 为空）。")
        else:
            conclusions.append(f"L4 有 {len(violations)} 项检查失败，见第 0 节，压测进程已返回非 0。")
    for c in conclusions:
        md.append(f"- {c}")
    md.append("")
    md.append("### 适用范围与已知限制")
    md.append("")
    md.append("- 单机单 JVM 同进程压测（REMOTE 为回环），结果适合做分层对比和回归，不能代表生产环境的绝对吞吐。")
    md.append("- REMOTE 只在一台机器上通过 TCP 回环跑一次，样本量小，受进程调度顺序影响，只作参考，不参与失败判定。")
    md.append("- 延迟是闭环压测下的近似值，不是固定速率开环；跨机网络、ClassLoader 级卸载、"
              "与同类框架的对比还需要单独测。")
    md.append("- REPORT.md 里的数字都来自本次 `report.json`、`jmh-l1.json`、`gc-summary.json`；"
              "CI 门禁见 `.github/workflows/benchmark.yml`。")
    md.append("")

    out = out_dir / "REPORT.md"
    out.write_text("\n".join(md), encoding="utf-8")
    print(f"已生成 {out}（{len(scenarios)} 条场景记录，检查失败 {len(violations)} 项）")


if __name__ == "__main__":
    main()
