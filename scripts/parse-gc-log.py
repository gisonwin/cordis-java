#!/usr/bin/env python3
"""解析 -Xlog:gc* 日志，统计 GC 次数、停顿总和与最大 STW 停顿。

用法：python3 scripts/parse-gc-log.py <gc.log> [out.json]
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

# 示例：[2026-12-22T15:03:55.123+0800][info][gc] GC(12) Pause Young (Normal) (G1 Evacuation Pause) 200M->50M(1024M) 12.345ms
PAT = re.compile(r"GC\(\d+\).*?\b(\d+(?:\.\d+)?)ms")


def main() -> None:
    log = Path(sys.argv[1])
    out = Path(sys.argv[2]) if len(sys.argv) > 2 else log.with_suffix(".summary.json")
    pauses: list[float] = []
    if log.exists():
        for line in log.read_text(encoding="utf-8", errors="replace").splitlines():
            m = PAT.search(line)
            if m:
                pauses.append(float(m.group(1)))
    result = {
        "gcEvents": len(pauses),
        "totalPauseMs": round(sum(pauses), 3),
        "maxPauseMs": round(max(pauses), 3) if pauses else 0.0,
        "avgPauseMs": round(sum(pauses) / len(pauses), 3) if pauses else 0.0,
        "p99PauseMs": round(sorted(pauses)[int(0.99 * (len(pauses) - 1))], 3) if pauses else 0.0,
    }
    out.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
