#!/usr/bin/env python3
"""对比两份 benchmark 报告，做 CI 性能回归门禁。

用法：python3 scripts/compare-benchmark.py <baseline.json> <current.json> [thresholds.json]

按 label 对齐场景，检查：
  - QPS 下降超过阈值（默认 15%）
  - P99 延迟上升超过阈值（默认 20%，且绝对值 > 0.05ms 以忽略噪声）
  - 错误率上升超过阈值（默认 0.5%）
任一回归超出阈值则退出码 1（CI 门禁失败）。
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

DEFAULT_THRESHOLDS = {"qpsDropPct": 15.0, "p99RisePct": 20.0, "p99AbsMs": 0.05, "errorRateRise": 0.005}


def main() -> None:
    base = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    curr = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
    th = DEFAULT_THRESHOLDS
    if len(sys.argv) > 3:
        th.update(json.loads(Path(sys.argv[3]).read_text(encoding="utf-8")))

    bmap = {s["label"]: s["metrics"] for s in base.get("scenarios", [])}
    cmap = {s["label"]: s["metrics"] for s in curr.get("scenarios", [])}
    regressions: list[str] = []
    compared = 0

    for label, cm in cmap.items():
        bm = bmap.get(label)
        if not bm:
            continue
        compared += 1
        bqps, cqps = bm["qps"], cm["qps"]
        if bqps > 0:
            drop = (bqps - cqps) / bqps * 100
            if drop > th["qpsDropPct"]:
                regressions.append(f"{label}: QPS 下降 {drop:.1f}% ({bqps:.0f} -> {cqps:.0f})")
        bp99, cp99 = bm["p99Ms"], cm["p99Ms"]
        if bp99 > 0 and cp99 - bp99 > th["p99AbsMs"]:
            rise = (cp99 - bp99) / bp99 * 100
            if rise > th["p99RisePct"]:
                regressions.append(f"{label}: P99 上升 {rise:.1f}% ({bp99:.4f} -> {cp99:.4f} ms)")
        if cm["errorRate"] - bm["errorRate"] > th["errorRateRise"]:
            regressions.append(f"{label}: 错误率上升 {bm['errorRate']:.4f} -> {cm['errorRate']:.4f}")

    print(f"对比场景数：{compared}，回归数：{len(regressions)}")
    for r in regressions:
        print("  [REGRESSION]", r)
    if compared == 0:
        print("警告：没有可比场景", file=sys.stderr)
        sys.exit(2)
    sys.exit(1 if regressions else 0)


if __name__ == "__main__":
    main()
