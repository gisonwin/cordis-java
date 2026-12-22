#!/usr/bin/env python3
"""对比两份 benchmark 报告，做 CI 性能回归门禁。

用法：python3 scripts/compare-benchmark.py <baseline.json> <current.json> [thresholds.json]

按 label 对齐场景，重复 label（多轮重复测量）先取均值再对比，检查：
  - QPS 下降超过阈值（默认 15%）
  - P99 延迟上升超过阈值（默认 20%，且绝对值 > 0.05ms 以忽略噪声）
  - 错误率上升超过阈值（默认 0.5%）

仅 enforcePrefixes（默认 L1/L2）中的稳定场景硬阻断；其余场景（L3/L4/REMOTE）
的波动只输出 [REPORT-ONLY] 报告，不影响退出码。任一阻断回归超出阈值则退出码 1。
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

DEFAULT_THRESHOLDS = {
    "qpsDropPct": 15.0,
    "p99RisePct": 20.0,
    "p99AbsMs": 0.05,
    "errorRateRise": 0.005,
    "enforcePrefixes": ["L1", "L2"],
}


def aggregate_metrics(report: dict) -> dict[str, dict[str, float]]:
    """按 label 聚合重复场景：多轮测量取 qps/p99Ms/errorRate 算术均值。"""
    groups: dict[str, list[dict]] = {}
    for scenario in report.get("scenarios", []):
        groups.setdefault(scenario["label"], []).append(scenario.get("metrics", {}))
    result: dict[str, dict[str, float]] = {}
    for label, metrics_list in groups.items():
        n = len(metrics_list)
        result[label] = {
            key: sum(float(m.get(key, 0.0) or 0.0) for m in metrics_list) / n
            for key in ("qps", "p99Ms", "errorRate")
        }
    return result


def main() -> None:
    base = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    curr = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
    th = dict(DEFAULT_THRESHOLDS)
    if len(sys.argv) > 3:
        th.update(json.loads(Path(sys.argv[3]).read_text(encoding="utf-8")))

    bmap = aggregate_metrics(base)
    cmap = aggregate_metrics(curr)
    enforce_prefixes = tuple(th["enforcePrefixes"])
    blocking: list[str] = []
    report_only: list[str] = []
    compared = 0

    for label, cm in cmap.items():
        bm = bmap.get(label)
        if not bm:
            continue
        compared += 1
        enforced = label.startswith(enforce_prefixes)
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
        if cm["errorRate"] - bm["errorRate"] > th["errorRateRise"]:
            findings.append(f"{label}: 错误率上升 {bm['errorRate']:.4f} -> {cm['errorRate']:.4f}")
        if enforced:
            blocking.extend(findings)
        else:
            report_only.extend(findings)

    print(f"对比场景数：{compared}，阻断回归数：{len(blocking)}，仅报告波动：{len(report_only)}")
    for r in blocking:
        print("  [REGRESSION]", r)
    for r in report_only:
        print("  [REPORT-ONLY]", r)
    if compared == 0:
        print("警告：没有可比场景", file=sys.stderr)
        sys.exit(2)
    sys.exit(1 if blocking else 0)


if __name__ == "__main__":
    main()
