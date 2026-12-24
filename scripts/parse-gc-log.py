#!/usr/bin/env python3
"""解析 -Xlog:gc* 日志，统计 GC 次数、停顿总和与最大 STW 停顿。

用法：python3 scripts/parse-gc-log.py <gc.log> [out.json]

只统计 [info][gc] 的 Pause 行（每次 STW 收集一条），不把 [gc,phases] 的子阶段耗时重复计入。
"""
from __future__ import annotations

import json
import math
import re
import sys
from pathlib import Path

# 示例：[2026-12-22T15:03:55.123+0800][info][gc          ] GC(12) Pause Young (Normal) (G1 Evacuation Pause) 200M->50M(1024M) 12.345ms
PAT = re.compile(r"\]\[info\]\[gc\s*\]\s*GC\(\d+\)\s+Pause.*?\b(\d+(?:\.\d+)?)ms")


def parse_log(text: str) -> dict[str, float | int]:
    pauses: list[float] = []
    for line in text.splitlines():
        m = PAT.search(line)
        if m:
            pauses.append(float(m.group(1)))
    ordered = sorted(pauses)
    p99_idx = max(0, math.ceil(0.99 * len(ordered)) - 1) if ordered else 0
    return {
        "gcEvents": len(pauses),
        "totalPauseMs": round(sum(pauses), 3),
        "maxPauseMs": round(ordered[-1], 3) if ordered else 0.0,
        "avgPauseMs": round(sum(pauses) / len(pauses), 3) if ordered else 0.0,
        "p99PauseMs": round(ordered[p99_idx], 3) if ordered else 0.0,
    }


def main() -> None:
    if len(sys.argv) < 2:
        raise SystemExit("用法: parse-gc-log.py <gc.log> [out.json]")
    log = Path(sys.argv[1])
    out = Path(sys.argv[2]) if len(sys.argv) > 2 else log.with_suffix(".summary.json")
    result = parse_log(log.read_text(encoding="utf-8", errors="replace")) if log.exists() else parse_log("")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
