#!/usr/bin/env python3
"""对比基线报告和当前报告，检查性能回归。

用法：
    compare-benchmark.py <baseline.json[,b2.json]> <current.json[,c2.json]> \
        [thresholds.json] [--jmh-baseline PATH[,PATH]] [--jmh-current PATH[,PATH]]

同一侧可以传多份报告（逗号分隔）。每个场景先在报告内取中位数，再在报告之间取中位数，
这样 CI 交错跑多轮时可以压掉共享 Runner 的单次抖动。

检查内容：
  - 新出现的 violations（资源泄漏、失败回退问题）
  - 基线里有、当前缺失的强制场景（默认 L2；L1 原语门禁由 JMH 承担）
  - QPS 下降；P99 / P999 上升（都要超过绝对值门槛，避免计时粒度误报）；错误率上升
  - JMH L1 吞吐下降
  - 环境信息变化（默认只打印，thresholds.envBlocking=true 时失败）

enforcePrefixes（默认仅 L2）里的场景超阈值返回 1；L1 Harness（仅 gRPC）、L3/L4/REMOTE 只打印；
L1 原语回归由 JMH 对比单独拦截。
"""
from __future__ import annotations

import argparse
import collections
import json
import statistics
import sys
from pathlib import Path

DEFAULT_THRESHOLDS = {
    "qpsDropPct": 15.0,
    "p99RisePct": 20.0,
    "p99AbsMs": 0.001,
    "p999RisePct": 30.0,
    "p999AbsMs": 0.001,
    "errorRateRise": 0.005,
    "jmhQpsDropPct": 15.0,
    "enforcePrefixes": ["L2"],
    "envBlocking": False,
    "failOnMissing": True,
}

METRIC_KEYS = ("qps", "p99Ms", "p999Ms", "maxMs", "errorRate")

ENV_KEYS = ("jdk", "os", "osArch", "availableProcessors", "gcCollectors")


def load_reports(spec: str) -> list[dict]:
    paths = [p.strip() for p in spec.split(",") if p.strip()]
    if not paths:
        raise SystemExit("未提供报告路径")
    reports = []
    for p in paths:
        path = Path(p)
        if not path.exists():
            raise SystemExit(f"报告不存在: {path}")
        reports.append(json.loads(path.read_text(encoding="utf-8")))
    return reports


def median_metrics(reports: list[dict]) -> dict[str, dict[str, float]]:
    """每份报告内按 label 取中位数，再跨报告取中位数。"""
    per_report: dict[str, list[dict[str, float]]] = {}
    for report in reports:
        groups: dict[str, list[dict]] = {}
        for scenario in report.get("scenarios", []):
            groups.setdefault(scenario["label"], []).append(scenario.get("metrics") or {})
        for label, metrics_list in groups.items():
            merged = {}
            for key in METRIC_KEYS:
                vals = [float(m.get(key, 0.0) or 0.0) for m in metrics_list]
                merged[key] = statistics.median(vals)
            merged["samples"] = len(metrics_list)
            per_report.setdefault(label, []).append(merged)

    result: dict[str, dict[str, float]] = {}
    for label, runs in per_report.items():
        agg = {}
        for key in METRIC_KEYS:
            agg[key] = statistics.median([run[key] for run in runs])
        agg["reports"] = len(runs)
        agg["samples"] = sum(run["samples"] for run in runs)
        result[label] = agg
    return result


def collect_violations(reports: list[dict]) -> collections.Counter[str]:
    """统计每条 violation 的出现次数。"""
    out: collections.Counter[str] = collections.Counter()
    for report in reports:
        for violation in report.get("violations", []) or []:
            out[str(violation)] += 1
    return out


def env_mismatches(base_reports: list[dict], curr_reports: list[dict]) -> list[str]:
    def env_values(reports: list[dict], key: str) -> set[str]:
        return {json.dumps(r.get("environment", {}).get(key), sort_keys=True, ensure_ascii=False)
                for r in reports}

    diffs = []
    for key in ENV_KEYS:
        b = env_values(base_reports, key)
        c = env_values(curr_reports, key)
        if b != c:
            diffs.append(f"{key}: {sorted(b)!r} -> {sorted(c)!r}")
    return diffs


def load_jmh(paths: list[Path]) -> dict[str, list[float]]:
    scores: dict[str, list[float]] = {}
    for path in paths:
        if not path.exists():
            raise SystemExit(f"JMH 报告不存在: {path}")
        data = json.loads(path.read_text(encoding="utf-8"))
        for item in data.get("benchmarks", []):
            name = item.get("name", "").split(".")[-1]
            scores.setdefault(name, []).append(float(item.get("score", 0.0)))
    return scores


def parse_jmh_paths(spec: str | None) -> list[Path]:
    if not spec:
        return []
    return [Path(p.strip()) for p in spec.split(",") if p.strip()]


def main() -> None:
    parser = argparse.ArgumentParser(add_help=True)
    parser.add_argument("baseline")
    parser.add_argument("current")
    parser.add_argument("thresholds", nargs="?")
    parser.add_argument("--jmh-baseline")
    parser.add_argument("--jmh-current")
    args = parser.parse_args()

    th = dict(DEFAULT_THRESHOLDS)
    if args.thresholds:
        th.update(json.loads(Path(args.thresholds).read_text(encoding="utf-8")))

    base_reports = load_reports(args.baseline)
    curr_reports = load_reports(args.current)
    bmap = median_metrics(base_reports)
    cmap = median_metrics(curr_reports)
    enforce_prefixes = tuple(th["enforcePrefixes"])
    blocking: list[str] = []
    report_only: list[str] = []

    # 1) 资源和回退问题：新出现或次数增加都失败
    b_viol = collect_violations(base_reports)
    c_viol = collect_violations(curr_reports)
    for violation, count in c_viol.items():
        base_count = b_viol.get(violation, 0)
        if count > base_count:
            detail = f"（{base_count} -> {count} 次）" if base_count > 0 else f"（{count} 次）"
            blocking.append(f"存在问题: {violation}{detail}")

    # 2) 环境是否一致
    diffs = env_mismatches(base_reports, curr_reports)
    if diffs:
        msg = "环境不一致: " + "; ".join(diffs)
        (blocking if th.get("envBlocking") else report_only).append(msg)

    compared = 0
    # 3) 场景对比，缺失的场景单独处理
    for label, bm in bmap.items():
        cm = cmap.get(label)
        enforced = label.startswith(enforce_prefixes)
        if cm is None:
            if th.get("failOnMissing", True) and enforced:
                blocking.append(f"{label}: 当前报告缺失该场景")
            else:
                report_only.append(f"{label}: 当前报告缺失该场景")
            continue
        compared += 1
        findings: list[str] = []
        bqps, cqps = bm["qps"], cm["qps"]
        if bqps > 0:
            drop = (bqps - cqps) / bqps * 100
            if drop > th["qpsDropPct"]:
                findings.append(f"{label}: QPS 下降 {drop:.1f}% ({bqps:.0f} -> {cqps:.0f})")
        bp99, cp99 = bm["p99Ms"], cm["p99Ms"]
        if bp99 > 0 and cp99 - bp99 > th["p99AbsMs"]:
            rise = (cp99 - bp99) / bp99 * 100
            if rise > th["p99RisePct"]:
                findings.append(f"{label}: P99 上升 {rise:.1f}% ({bp99:.4f} -> {cp99:.4f} ms)")
        bp999, cp999 = bm["p999Ms"], cm["p999Ms"]
        if bp999 > 0 and cp999 - bp999 > th["p999AbsMs"]:
            rise = (cp999 - bp999) / bp999 * 100
            if rise > th["p999RisePct"]:
                findings.append(f"{label}: P999 上升 {rise:.1f}% ({bp999:.4f} -> {cp999:.4f} ms)")
        if cm["errorRate"] - bm["errorRate"] > th["errorRateRise"]:
            findings.append(f"{label}: 错误率上升 {bm['errorRate']:.4f} -> {cm['errorRate']:.4f}")
        # maxMs 受单次 GC/JIT 抖动影响大，只做提示不做门禁
        bmax, cmax = bm["maxMs"], cm["maxMs"]
        if bmax > 0 and cmax > bmax * 2 and cmax - bmax > 1.0:
            report_only.append(f"{label}: Max 上升 {bmax:.3f} -> {cmax:.3f} ms（仅提示）")
        if enforced:
            blocking.extend(findings)
        else:
            report_only.extend(findings)

    for label in cmap:
        if label not in bmap:
            report_only.append(f"{label}: 基线中无此场景（新增或改名）")

    # 4) JMH L1 吞吐对比
    jmh_base = load_jmh(parse_jmh_paths(args.jmh_baseline))
    jmh_curr = load_jmh(parse_jmh_paths(args.jmh_current))
    jmh_compared = 0
    if jmh_base or jmh_curr:
        for name, bvals in jmh_base.items():
            cvals = jmh_curr.get(name)
            if not cvals:
                blocking.append(f"JMH {name}: 当前报告缺失该基准")
                continue
            jmh_compared += 1
            bscore = statistics.median(bvals)
            cscore = statistics.median(cvals)
            if bscore > 0:
                drop = (bscore - cscore) / bscore * 100
                if drop > th["jmhQpsDropPct"]:
                    blocking.append(f"JMH {name}: 吞吐下降 {drop:.1f}% ({bscore:.0f} -> {cscore:.0f})")

    print(f"对比场景数：{compared}（JMH {jmh_compared}），失败项：{len(blocking)}，仅报告：{len(report_only)}")
    for r in blocking:
        print("  [REGRESSION]", r)
    for r in report_only:
        print("  [REPORT-ONLY]", r)
    if compared == 0 and jmh_compared == 0:
        print("警告：没有可比场景", file=sys.stderr)
        sys.exit(2)
    sys.exit(1 if blocking else 0)


if __name__ == "__main__":
    main()
