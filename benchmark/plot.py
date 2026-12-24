#!/usr/bin/env python3
"""将 benchmark 报告（report.json）渲染为四层曲线/折线图。

用法：
    python3 benchmark/plot.py [report.json] [输出目录]

默认读取 docs/evidence/benchmark/report.json，输出到同目录。
依赖：matplotlib（建议用 venv 安装：pip install matplotlib）。
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib import font_manager

# 优先使用系统已安装的中文字体，缺失时回退到 DejaVu Sans
_CJK_CANDIDATES = ["Noto Sans CJK SC", "Noto Sans CJK JP", "AR PL UMing CN", "WenQuanYi Zen Hei"]
_available = {f.name for f in font_manager.fontManager.ttflist}
_font = next((name for name in _CJK_CANDIDATES if name in _available), "DejaVu Sans")
plt.rcParams["font.sans-serif"] = [_font, "DejaVu Sans"]
plt.rcParams["axes.unicode_minus"] = False
plt.rcParams["figure.dpi"] = 120
plt.rcParams["savefig.bbox"] = "tight"

COLORS = ["#1f77b4", "#ff7f0e", "#2ca02c", "#d62728", "#9467bd", "#8c564b"]


def _series_of(scenario: dict) -> dict:
    s = scenario.get("series", [])
    if isinstance(s, dict):
        return s
    return {}


def _short(label: str) -> str:
    return label.replace("L1 ", "").replace("L2 ", "").replace("L3 ", "").replace("L4 ", "")


def _save(fig, out_dir: Path, name: str) -> None:
    path = out_dir / name
    fig.savefig(path)
    plt.close(fig)
    print(f"  -> {path}")


def plot_l1(scenarios: list[dict], out_dir: Path) -> None:
    l1 = [s for s in scenarios if s["label"].startswith("L1 ")]
    if not l1:
        return
    labels = [_short(s["label"]) for s in l1]
    m = [s["metrics"] for s in l1]
    xs = range(len(labels))

    # 吞吐曲线
    fig, ax = plt.subplots(figsize=(10, 4.5))
    qps = [x["qps"] for x in m]
    ax.plot(xs, qps, marker="o", color=COLORS[0], linewidth=2)
    ax.set_yscale("log")
    ax.set_xticks(list(xs))
    ax.set_xticklabels(labels, rotation=30, ha="right")
    ax.set_ylabel("吞吐 QPS（对数轴）")
    ax.set_title("L1 Harness · 场景吞吐")
    ax.grid(True, alpha=0.3)
    fig.tight_layout()
    _save(fig, out_dir, "l1_baseline_qps.png")

    # 延迟分位曲线
    fig, ax = plt.subplots(figsize=(10, 4.5))
    for key, color in zip(["p50Ms", "p90Ms", "p99Ms", "p999Ms"], COLORS):
        ax.plot(xs, [x[key] for x in m], marker="o", label=key.replace("Ms", ""), color=color, linewidth=2)
    ax.set_yscale("log")
    ax.set_xticks(list(xs))
    ax.set_xticklabels(labels, rotation=30, ha="right")
    ax.set_ylabel("延迟 ms（对数轴）")
    ax.set_title("L1 Harness · 延迟分位曲线")
    ax.legend()
    ax.grid(True, alpha=0.3)
    fig.tight_layout()
    _save(fig, out_dir, "l1_baseline_latency.png")


def plot_l2(scenarios: list[dict], out_dir: Path) -> None:
    # 并发阶梯：QPS 与 P99 双轴折线
    ramp = [s for s in scenarios if "ramp threads=" in s["label"]]
    if ramp:
        groups: dict[int, list[dict]] = {}
        for s in ramp:
            t = int(s["label"].split("ramp threads=")[1].split()[0])
            groups.setdefault(t, []).append(s["metrics"])
        tx = sorted(groups)
        qps = [sum(x["qps"] for x in groups[t]) / len(groups[t]) for t in tx]
        p99 = [sum(x["p99Ms"] for x in groups[t]) / len(groups[t]) for t in tx]
        p999 = [sum(x["p999Ms"] for x in groups[t]) / len(groups[t]) for t in tx]
        fig, ax1 = plt.subplots(figsize=(9, 4.5))
        ax1.plot(tx, qps, marker="o", color=COLORS[0], linewidth=2, label="QPS")
        ax1.set_xlabel("并发线程数")
        ax1.set_ylabel("吞吐 QPS", color=COLORS[0])
        ax1.tick_params(axis="y", labelcolor=COLORS[0])
        ax2 = ax1.twinx()
        ax2.plot(tx, p99, marker="s", color=COLORS[1], linewidth=2, label="P99 ms")
        ax2.plot(tx, p999, marker="^", color=COLORS[2], linewidth=2, label="P999 ms")
        ax2.set_ylabel("延迟 ms", color=COLORS[1])
        ax1.set_title("L2 并发阶梯 · 吞吐拐点与长尾延迟")
        ax1.grid(True, alpha=0.3)
        fig.tight_layout()
        _save(fig, out_dir, "l2_concurrency_knee.png")

    # 插件规模 × payload 曲线
    matrix = [s for s in scenarios if "chain=" in s["label"] and "payload=" in s["label"]
              and "ramp" not in s["label"] and "diamond" not in s["label"]]
    if matrix:
        sizes = sorted({int(s["label"].split("chain=")[1].split()[0]) for s in matrix})
        payloads = sorted({s["label"].split("payload=")[1] for s in matrix})
        fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(11, 4.5))
        for p_idx, payload in enumerate(payloads):
            points = []
            for n in sizes:
                m = next((s["metrics"] for s in matrix
                          if f"chain={n} " in s["label"] and f"payload={payload}" in s["label"]), None)
                if m is not None:
                    points.append((n, m))
            if not points:
                continue
            xs = [n for n, _ in points]
            ax1.plot(xs, [m["qps"] for _, m in points], marker="o", color=COLORS[p_idx], label=payload)
            ax2.plot(xs, [m["p99Ms"] for _, m in points], marker="o", color=COLORS[p_idx], label=payload)
        ax1.set_xlabel("插件链长度")
        ax1.set_ylabel("吞吐 QPS")
        ax1.set_title("L2 插件规模 · 吞吐")
        ax1.legend(title="payload")
        ax1.grid(True, alpha=0.3)
        ax2.set_xlabel("插件链长度")
        ax2.set_ylabel("P99 ms")
        ax2.set_title("L2 插件规模 · P99 延迟")
        ax2.legend(title="payload")
        ax2.grid(True, alpha=0.3)
        fig.tight_layout()
        _save(fig, out_dir, "l2_plugin_scale.png")


def plot_l3(scenarios: list[dict], out_dir: Path) -> None:
    for s in scenarios:
        if not s["label"].startswith("L3 "):
            continue
        series = _series_of(s)
        seconds = series.get("seconds", [])
        swaps = series.get("swaps", [])
        if not seconds:
            continue
        if "resolver burst" in s["label"]:
            slug = "resolver_burst"
        elif "burst" in s["label"]:
            slug = "burst"
        elif "resolver" in s["label"]:
            slug = "unload"
        else:
            slug = "reloader"
        sec = [x["sec"] for x in seconds]
        qps = [x["windowQps"] for x in seconds]
        p99 = [x["p99Ms"] for x in seconds]
        p999 = [x["p999Ms"] for x in seconds]
        errs = [x["errors"] for x in seconds]

        fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(10, 7), sharex=True,
                                       gridspec_kw={"height_ratios": [2, 1]})
        ax1.plot(sec, qps, marker="o", color=COLORS[0], linewidth=2, label="窗口 QPS")
        ax1.set_ylabel("吞吐 QPS")
        ax1.set_title(f"L3 热插拔冲击 · {_short(s['label'])}")
        ax1.grid(True, alpha=0.3)
        ax1.legend(loc="upper left")
        ax_lat = ax1.twinx()
        ax_lat.plot(sec, p99, marker="s", color=COLORS[1], linewidth=1.8, label="P99 ms")
        ax_lat.plot(sec, p999, marker="^", color=COLORS[2], linewidth=1.8, label="P999 ms")
        ax_lat.set_ylabel("延迟 ms")
        ax_lat.legend(loc="upper right")

        ax2.plot(sec, errs, marker="x", color=COLORS[3], linewidth=1.8, label="累计错误数")
        ax2.set_xlabel("秒")
        ax2.set_ylabel("错误数")
        ax2.grid(True, alpha=0.3)
        ax2.legend(loc="upper left")

        for sw in swaps:
            ax1.axvline(sw["sec"], color=COLORS[4], linestyle="--", alpha=0.7)
            ax2.axvline(sw["sec"], color=COLORS[4], linestyle="--", alpha=0.7)
        fig.tight_layout()
        _save(fig, out_dir, f"l3_hotswap_{slug}.png")

        # 切换耗时折线
        if swaps:
            fig, ax = plt.subplots(figsize=(9, 3.8))
            xs = range(len(swaps))
            ax.plot(xs, [sw["durationMs"] for sw in swaps], marker="o", color=COLORS[4], linewidth=2)
            ax.set_xticks(list(xs))
            ax.set_xticklabels([f"#{i} {sw['type']}" for i, sw in enumerate(swaps)],
                               rotation=20, ha="right")
            ax.set_ylabel("切换耗时 ms")
            ax.set_title(f"L3 插件切换耗时 · {_short(s['label'])}")
            ax.grid(True, alpha=0.3)
            fig.tight_layout()
            _save(fig, out_dir, f"l3_swap_duration_{slug}.png")


def plot_remote(scenarios: list[dict], out_dir: Path) -> None:
    """独立进程 gRPC 跨进程视角的延迟分位对比。"""
    rem = [s for s in scenarios if s["label"].startswith("REMOTE ")]
    if not rem:
        return
    labels = [_short(s["label"]) for s in rem]
    m = [s["metrics"] for s in rem]
    xs = range(len(labels))
    fig, ax = plt.subplots(figsize=(9, 4.5))
    for key, color in zip(["p50Ms", "p90Ms", "p99Ms", "p999Ms"], COLORS):
        ax.plot(xs, [x[key] for x in m], marker="o", label=key.replace("Ms", ""), color=color, linewidth=2)
    ax.set_xticks(list(xs))
    ax.set_xticklabels(labels, rotation=20, ha="right")
    ax.set_ylabel("延迟 ms")
    ax.set_title("独立进程 gRPC 跨进程视角 · 延迟分位")
    ax.legend()
    ax.grid(True, alpha=0.3)
    fig.tight_layout()
    _save(fig, out_dir, "remote_grpc_latency.png")


def plot_jmh(jmh_report: Path, out_dir: Path) -> None:
    """JMH L1 吞吐及 99.9% 置信区间误差棒。"""
    if not jmh_report.exists():
        return
    data = json.loads(jmh_report.read_text(encoding="utf-8"))
    items = data.get("benchmarks", [])
    if not items:
        return
    names = [b["name"].split(".")[-1] for b in items]
    scores = [b["score"] for b in items]
    errors = [b["error"] or 0 for b in items]
    fig, ax = plt.subplots(figsize=(10, 4.5))
    ax.barh(names, scores, xerr=errors, color=COLORS[0], capsize=4, alpha=0.85)
    ax.set_xscale("log")
    ax.set_xlabel("吞吐 ops/s（对数轴，误差棒为 99.9% CI）")
    ax.set_title("L1 JMH 微基准 · 吞吐与置信区间")
    ax.grid(True, alpha=0.3, axis="x")
    fig.tight_layout()
    _save(fig, out_dir, "l1_jmh_throughput.png")


def plot_l4(scenarios: list[dict], out_dir: Path) -> None:
    for s in scenarios:
        if not s["label"].startswith("L4 "):
            continue
        cycles = _series_of(s).get("cycles", [])
        if not cycles:
            continue
        if "failure" in s["label"]:
            slug = "fallback"
        else:
            slug = "resolver" if "resolver" in s["label"] else "reloader"
        xs = [c["cycle"] for c in cycles]
        dur = [c["durationMs"] for c in cycles]

        fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(10, 7), sharex=True,
                                       gridspec_kw={"height_ratios": [1, 1]})
        ax1.plot(xs, dur, marker=".", color=COLORS[0], linewidth=1.2)
        ax1.set_ylabel("单次插拔耗时 ms")
        ax1.set_title(f"L4 高频插拔疲劳 · {_short(s['label'])}")
        ax1.grid(True, alpha=0.3)

        # 资源回收趋势（counts 归零/稳定即无泄漏）
        for key, color in [("children", COLORS[1]), ("effects", COLORS[2]),
                           ("listeners", COLORS[3]), ("cordisThreads", COLORS[4])]:
            ax2.plot(xs, [c.get(key, 0) for c in cycles], label=key, color=color, linewidth=1.5)
        ax2.set_xlabel("插拔轮次")
        ax2.set_ylabel("存活资源数")
        ax2.grid(True, alpha=0.3)
        ax2.legend(ncol=4)
        fig.tight_layout()
        _save(fig, out_dir, f"l4_fatigue_{slug}.png")


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    report = Path(sys.argv[1]) if len(sys.argv) > 1 else root / "docs/evidence/benchmark/report.json"
    out_dir = Path(sys.argv[2]) if len(sys.argv) > 2 else report.parent
    jmh_report = Path(sys.argv[3]) if len(sys.argv) > 3 else out_dir / "jmh-l1.json"
    out_dir.mkdir(parents=True, exist_ok=True)

    data = json.loads(report.read_text(encoding="utf-8"))
    scenarios = data.get("scenarios", [])
    print(f"报告：{report}（{len(scenarios)} 个场景，字体 {_font}）")
    plot_l1(scenarios, out_dir)
    plot_l2(scenarios, out_dir)
    plot_l3(scenarios, out_dir)
    plot_l4(scenarios, out_dir)
    plot_remote(scenarios, out_dir)
    plot_jmh(jmh_report, out_dir)


if __name__ == "__main__":
    main()
