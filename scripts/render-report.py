#!/usr/bin/env python3
"""根据 report.json、jmh-l1.json、gc-summary.json 生成 REPORT.md。

用法：
    python3 scripts/render-report.py [报告目录]
    python3 scripts/render-report.py --report OUT --jmh JMH_OUT --gc GC_SUMMARY --out REPORT_MD

默认目录为 docs/evidence/benchmark。报告里的数字都取自这三个文件，跑完压测后重新运行即可。
"""
from __future__ import annotations

import argparse
import json
import os
import statistics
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
    parser = argparse.ArgumentParser(description="根据 benchmark JSON 生成 REPORT.md")
    parser.add_argument("out_dir", nargs="?", help="报告目录（默认 docs/evidence/benchmark）")
    parser.add_argument("--report", type=Path, help="report.json 路径")
    parser.add_argument("--jmh", type=Path, help="jmh-l1.json 路径")
    parser.add_argument("--gc", type=Path, help="gc-summary.json 路径")
    parser.add_argument("--out", type=Path, help="REPORT.md 输出路径")
    args = parser.parse_args()

    report_path = args.report or (Path(args.out_dir) if args.out_dir else root / "docs/evidence/benchmark") / "report.json"
    out_dir = report_path.parent
    jmh_path = args.jmh or out_dir / "jmh-l1.json"
    gc_path = args.gc or out_dir / "gc-summary.json"
    out_path = args.out or out_dir / "REPORT.md"

    report = load(report_path)
    if report is None:
        raise SystemExit(f"缺少报告: {report_path}")
    jmh = load(jmh_path)
    gc = load(gc_path)

    def img(name: str) -> str | None:
        """返回图片相对链接；文件不存在时返回 None。"""
        p = out_dir / name
        if not p.exists():
            return None
        return f"![{Path(name).stem}]({os.path.relpath(p, out_path.parent)})"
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
    md.append(f"> 本文件由 `scripts/render-report.py` 根据 `{report_path.name}`、`{jmh_path.name}`、`{gc_path.name}` 生成；")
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
        ["原始数据", f"`{report_path.name}`（{len(scenarios)} 条记录 / {len(set(labels))} 个场景）、"
                    f"`{jmh_path.name}`、`{gc_path.name}`"],
        ["总耗时", f"{report.get('wallMs', 0) / 1000:.1f}s"],
    ]))
    md.append("")
    md.append("## 0. 测量方法")
    md.append("")
    md.append("- 延迟采集：每线程独立 `SingleWriterRecorder`，计数用 `LongAdder`；秒级窗口与全程分布由全部请求汇总。")
    md.append("- 延迟定义：纳秒精度 HdrHistogram；单次耗时取相邻两次完成间隔，闭环下近似补偿 coordinated omission。")
    md.append("- 热插拔时间：L3 切换线程在预热结束后启动，事件秒序号对应秒级采样窗口。")
    md.append("- 资源与回退检查：L4 对比资源基线与 GC 后存活堆，并验证坏配置回退与恢复；失败写入 `violations` 并返回非 0。")
    md.append("- L1 原语由第 1 节 JMH 度量并参与门禁；Harness 侧仅有 in-process gRPC unary 场景。")
    md.append("- 回归门禁：报告内与跨报告均取中位数；强制检查 L2 Harness 与 JMH L1 吞吐，以及 violations、缺失场景和环境信息。")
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
                  f"forks={jp.get('forks', '?')}、threads={jp.get('threads', '?')}。")
        md.append("")
        rows = []
        for b in jmh["benchmarks"]:
            name = b["name"].split(".")[-1]
            err = "n/a" if b.get("error") is None else f"±{b['error']:,.1f}"
            rows.append([f"`{name}`", fmt_qps(b["score"]), err, b.get("unit", "ops/s")])
        md.extend(table(["基准", "吞吐", "99.9% CI", "单位"], rows))
        md.append("")
        link = img("l1_jmh_throughput.png")
        if link:
            md.extend([link, ""])

    # L1 harness
    l1 = [s for s in find("L1 ")]
    if l1:
        md.append("## 2. L1 in-process gRPC（多线程 Harness）")
        md.append("")
        md.append("Harness 侧仅包含 in-process `GrpcTransport` unary 场景（不参与门禁）；内核原语见第 1 节 JMH。")
        md.append("")
        rows = []
        for s in l1:
            m = s["metrics"]
            rows.append([f"`{s['label'].replace('L1 ', '')}`", fmt_qps(m["qps"]),
                         f"{m['p99Ms']:.4f}", f"{m['p999Ms']:.4f}", f"{m['maxMs']:.3f}",
                         f"{m['errors']}"])
        md.extend(table(["场景", "QPS", "P99 ms", "P999 ms", "Max ms", "错误"], rows))
        md.append("")
        for name in ("l1_baseline_qps.png", "l1_baseline_latency.png"):
            link = img(name)
            if link:
                md.extend([link, ""])

    # L2
    l2_matrix = [s for s in scenarios if "L2 chain=" in s["label"] and "payload=" in s["label"]]
    l2_diamond = [s for s in scenarios if s["label"].startswith("L2 diamond")]
    l2_ramp = [s for s in scenarios if "ramp threads=" in s["label"]]
    l2_dispatch = [s for s in scenarios if s["label"].startswith("L2 dispatch")]
    if l2_matrix or l2_ramp or l2_dispatch:
        md.append("## 3. L2 静态插件稳态")
        md.append("")
        if l2_matrix:
            md.append("### 3.1 插件链长 × payload")
            md.append("")
            md.append("`EchoServiceImpl.echo` 将 payload 转成 `char[]` 后新建 `String`，并写入汇点对象，避免 JIT 消除拷贝；链长对比 1 与 20。")
            md.append("")
            rows = []
            for s in l2_matrix + l2_diamond:
                m = s["metrics"]
                rows.append([f"`{s['label'].replace('L2 ', '')}`", fmt_qps(m["qps"]),
                             f"{m['p99Ms']:.4f}", f"{m['p999Ms']:.4f}", f"{m['maxMs']:.3f}"])
            md.extend(table(["场景", "QPS", "P99 ms", "P999 ms", "Max ms"], rows))
            md.append("")
            link = img("l2_plugin_scale.png")
            if link:
                md.extend([link, ""])
        if l2_ramp:
            md.append("### 3.2 并发阶梯（每档多轮重复，同名记录按中位数聚合）")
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
                rows.append([str(t), f"{statistics.mean(qps):,.0f} ± {statistics.stdev(qps):,.0f}"
                                if len(qps) > 1 else fmt_qps(qps[0]),
                             f"{statistics.median(p99):.4f}",
                             f"{statistics.median(p999):.4f}",
                             f"{max(m['maxMs'] for m in ms):.3f}"])
            md.extend(table(["并发线程", "QPS（均值±样本标准差）", "P99 中位数 ms", "P999 中位数 ms", "Max ms"], rows))
            md.append("")
            link = img("l2_concurrency_knee.png")
            if link:
                md.extend([link, ""])
        if l2_dispatch:
            md.append("### 3.3 事件分发模式")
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
            link = img(f"l3_hotswap_{slug}.png")
            if link:
                md.extend([link, ""])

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
            link = img(f"l4_fatigue_{slug}.png")
            if link:
                md.extend([link, ""])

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
                md.append(f"> 注意：叠加切换吞吐（{fmt_qps(swap_q)}）高于稳态（{fmt_qps(steady_q)}）；REMOTE 数据仅作参考。")
                md.append("")
        link = img("remote_grpc_latency.png")
        if link:
            md.extend([link, ""])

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

    md.append("## 8. 结论")
    md.append("")
    conclusions: list[str] = []
    if l1:
        grpc = [s for s in l1 if "grpc" in s["label"]]
        if grpc:
            g = grpc[0]
            conclusions.append(f"L1 in-process gRPC unary：{fmt_qps(g['metrics']['qps'])} ops/s，"
                               f"P99 {g['metrics']['p99Ms']:.3f} ms。")
        non_grpc = [s for s in l1 if "grpc" not in s["label"]]
        if non_grpc:
            lo = min(non_grpc, key=lambda s: s["metrics"]["qps"])
            hi = max(non_grpc, key=lambda s: s["metrics"]["qps"])
            conclusions.append(f"L1 Harness 进程内原语 QPS：{fmt_qps(lo['metrics']['qps'])} ~ {fmt_qps(hi['metrics']['qps'])}。")
    if l2_matrix:
        by_size: dict[tuple[int, str], float] = {}
        for s in l2_matrix:
            name = s["label"]
            size = int(name.split("chain=")[1].split()[0])
            payload = name.split("payload=")[1]
            by_size[(size, payload)] = s["metrics"]["qps"]
        if (1, "64B") in by_size and (20, "64B") in by_size:
            q1, q20 = by_size[(1, "64B")], by_size[(20, "64B")]
            diff = (q20 - q1) / q1 * 100 if q1 > 0 else 0
            conclusions.append(f"64B payload：chain=1 {fmt_qps(q1)} ops/s，chain=20 {fmt_qps(q20)} ops/s（{diff:+.1f}%）。")
        if (20, "64B") in by_size and (20, "10240B") in by_size:
            q64, q10 = by_size[(20, "64B")], by_size[(20, "10240B")]
            ratio = q64 / q10 if q10 > 0 else 0
            conclusions.append(f"chain=20：64B {fmt_qps(q64)} ops/s，10240B {fmt_qps(q10)} ops/s（{ratio:.1f}x）。")
    if l2_ramp:
        peak = max(l2_ramp, key=lambda s: s["metrics"]["qps"])
        conclusions.append(f"L2 并发阶梯峰值：`{peak['label']}`，{fmt_qps(peak['metrics']['qps'])} ops/s，"
                           f"max {peak['metrics']['maxMs']:.3f} ms。")
    if l3:
        resolver_errs = [s for s in l3 if s["label"].startswith("L3 resolver")]
        reloader_errs = [s for s in l3 if not s["label"].startswith("L3 resolver")]
        if resolver_errs and reloader_errs:
            msg = ("L3 错误数：resolver 路径 "
                   + "、".join(f"{s['metrics']['errors']}（{s['label']}）" for s in resolver_errs)
                   + "；ConfigReloader 路径 "
                   + "、".join(f"{s['metrics']['errors']}（{s['label']}）" for s in reloader_errs) + "。")
            conclusions.append(msg)
    if l4:
        if not violations:
            conclusions.append("L4 资源检查全部通过（`violations` 为空）。")
        else:
            conclusions.append(f"L4 有 {len(violations)} 项检查失败，见第 0 节。")
    for c in conclusions:
        md.append(f"- {c}")
    md.append("")
    md.append("### 适用范围与已知限制")
    md.append("")
    md.append("- 单机单 JVM 同进程压测（REMOTE 为回环），结果适合做分层对比和回归，不能代表生产环境的绝对吞吐。")
    md.append("- REMOTE 只在一台机器上通过 TCP 回环跑一次，样本量小，受进程调度顺序影响，只作参考，不参与失败判定。")
    md.append("- 延迟是闭环压测下的近似值，不是固定速率开环；跨机网络、ClassLoader 级卸载、"
              "与同类框架的对比还需要单独测。")
    md.append(f"- REPORT.md 里的数字都来自本次 `{report_path.name}`、`{jmh_path.name}`、`{gc_path.name}`；"
              "CI 门禁见 `.github/workflows/benchmark.yml`。")
    md.append("")

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(md), encoding="utf-8")
    print(f"已生成 {out_path}（{len(scenarios)} 条场景记录，检查失败 {len(violations)} 项）")


if __name__ == "__main__":
    main()
