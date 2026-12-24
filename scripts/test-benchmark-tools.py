#!/usr/bin/env python3
"""Benchmark 辅助脚本回归测试（无需第三方依赖）。

用法：python3 scripts/test-benchmark-tools.py
"""
from __future__ import annotations

import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"


def load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


parse_gc = load_module("parse_gc_log", SCRIPTS / "parse-gc-log.py")
compare = load_module("compare_benchmark", SCRIPTS / "compare-benchmark.py")

SAMPLE_GC = "\n".join([
    "[2026-12-24T08:24:16.134+0800][info][gc,init] Version: 21.0.5",
    "[2026-12-24T08:24:23.006+0800][info][gc,start    ] GC(0) Pause Young (Normal) (G1 Evacuation Pause)",
    "[2026-12-24T08:24:23.020+0800][info][gc,phases   ] GC(0)   Pre Evacuate Collection Set: 0.4ms",
    "[2026-12-24T08:24:23.020+0800][info][gc,phases   ] GC(0)   Evacuate Collection Set: 10.2ms",
    "[2026-12-24T08:24:23.020+0800][info][gc          ] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 52M->5M(1024M) 14.437ms",
    "[2026-12-24T08:24:23.334+0800][info][gc          ] GC(1) Pause Young (Normal) (G1 Evacuation Pause) 58M->5M(1024M) 6.870ms",
])


class ParseGcLogTest(unittest.TestCase):
    def test_counts_only_gc_pause_lines(self):
        result = parse_gc.parse_log(SAMPLE_GC)
        self.assertEqual(2, result["gcEvents"])
        self.assertEqual(21.307, result["totalPauseMs"])
        self.assertEqual(14.437, result["maxPauseMs"])
        self.assertEqual(10.653, result["avgPauseMs"])
        self.assertEqual(14.437, result["p99PauseMs"])

    def test_empty_log(self):
        self.assertEqual(0, parse_gc.parse_log("")["gcEvents"])

    def test_cli_requires_argument(self):
        proc = subprocess.run([sys.executable, str(SCRIPTS / "parse-gc-log.py")],
                              capture_output=True, text=True)
        self.assertNotEqual(0, proc.returncode)
        self.assertIn("用法", proc.stderr)


class RenderReportTest(unittest.TestCase):
    def test_custom_report_and_jmh_paths(self):
        sample = ROOT / "docs/evidence/benchmark/report.json"
        jmh = ROOT / "docs/evidence/benchmark/jmh-l1.json"
        if not sample.exists() or not jmh.exists():
            self.skipTest("缺少证据文件")
        with tempfile.TemporaryDirectory() as d:
            out = Path(d)
            (out / "r1.json").write_text(sample.read_text(encoding="utf-8"), encoding="utf-8")
            (out / "jmh-r1.json").write_text(jmh.read_text(encoding="utf-8"), encoding="utf-8")
            proc = subprocess.run([
                sys.executable, str(SCRIPTS / "render-report.py"),
                "--report", str(out / "r1.json"),
                "--jmh", str(out / "jmh-r1.json"),
                "--gc", str(out / "missing-gc.json"),
                "--out", str(out / "REPORT.md"),
            ], capture_output=True, text=True)
            self.assertEqual(0, proc.returncode, proc.stderr)
            md = (out / "REPORT.md").read_text(encoding="utf-8")
            self.assertIn("`r1.json`", md)
            self.assertIn("`jmh-r1.json`", md)
            self.assertIn("L1 零插件基线（JMH 微基准）", md)
            self.assertNotIn("![](", md)
            # 无 PNG 时不得生成坏图链
            self.assertNotIn(".png)", md)


class CompareBenchmarkTest(unittest.TestCase):
    def test_violation_frequency_increase_is_blocking(self):
        base = {"scenarios": [{"label": "L1 x", "metrics": {"qps": 100, "p99Ms": 1, "p999Ms": 2,
                                                         "maxMs": 3, "errorRate": 0}}],
                "violations": ["leak"], "environment": {}}
        curr = {"scenarios": [{"label": "L1 x", "metrics": {"qps": 100, "p99Ms": 1, "p999Ms": 2,
                                                         "maxMs": 3, "errorRate": 0}}],
                "violations": ["leak", "leak"], "environment": {}}
        with tempfile.TemporaryDirectory() as d:
            b = Path(d) / "b.json"
            c = Path(d) / "c.json"
            b.write_text(json.dumps(base), encoding="utf-8")
            c.write_text(json.dumps(curr), encoding="utf-8")
            proc = subprocess.run([sys.executable, str(SCRIPTS / "compare-benchmark.py"),
                                   str(b), str(c)], capture_output=True, text=True)
            self.assertEqual(1, proc.returncode, proc.stdout + proc.stderr)
            self.assertIn("1 -> 2 次", proc.stdout)

    def test_l1_missing_scenario_is_report_only(self):
        self.assertEqual(["L2"], compare.DEFAULT_THRESHOLDS["enforcePrefixes"])
        metric = {"qps": 100, "p99Ms": 1, "p999Ms": 2, "maxMs": 3, "errorRate": 0}
        base = {"scenarios": [
            {"label": "L1 resolve", "metrics": metric},
            {"label": "L2 chain=20 payload=64B", "metrics": metric},
        ], "violations": [], "environment": {}}
        curr = {"scenarios": [
            {"label": "L2 chain=20 payload=64B", "metrics": metric},
        ], "violations": [], "environment": {}}
        with tempfile.TemporaryDirectory() as d:
            b = Path(d) / "b.json"
            c = Path(d) / "c.json"
            b.write_text(json.dumps(base), encoding="utf-8")
            c.write_text(json.dumps(curr), encoding="utf-8")
            proc = subprocess.run([sys.executable, str(SCRIPTS / "compare-benchmark.py"),
                                   str(b), str(c)], capture_output=True, text=True)
            self.assertEqual(0, proc.returncode, proc.stdout + proc.stderr)
            self.assertIn("L1 resolve: 当前报告缺失该场景", proc.stdout)
            self.assertIn("[REPORT-ONLY]", proc.stdout)

    def test_null_metrics_do_not_crash(self):
        report = {"scenarios": [{"label": "L1 x", "metrics": None}], "violations": [], "environment": {}}
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "r.json"
            p.write_text(json.dumps(report), encoding="utf-8")
            proc = subprocess.run([sys.executable, str(SCRIPTS / "compare-benchmark.py"),
                                   str(p), str(p)], capture_output=True, text=True)
            self.assertEqual(0, proc.returncode, proc.stdout + proc.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
