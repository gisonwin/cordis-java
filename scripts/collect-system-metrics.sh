#!/usr/bin/env bash
# 采集压测期间的 CPU 利用率、上下文切换与（可选）async-profiler 火焰图。
# 用法：scripts/collect-system-metrics.sh <pid> <out-dir>
# 环境变量：ASPROF_DURATION 指定火焰图采样秒数（默认 300）。
set -euo pipefail

PID="${1:?usage: collect-system-metrics.sh <pid> <out-dir>}"
OUT="${2:-docs/evidence/benchmark/system}"
ASPROF_DURATION="${ASPROF_DURATION:-300}"
mkdir -p "$OUT"

have() { command -v "$1" >/dev/null 2>&1; }

PIDS=()
cleanup() {
  local p
  for p in ${PIDS[@]+"${PIDS[@]}"}; do
    kill "$p" 2>/dev/null || true
  done
}
trap cleanup EXIT
trap 'exit 0' TERM INT

if have pidstat; then
  # -u: CPU 利用率；-w: 自愿/非自愿上下文切换；-t: 按线程
  # pidstat 会在目标进程退出后自行结束，长计数避免采集中途被截断
  pidstat -u -t -p "$PID" 1 86400 > "$OUT/cpu-by-thread.txt" 2>&1 &
  P1=$!
  PIDS+=("$P1")
  pidstat -w -p "$PID" 1 86400 > "$OUT/context-switch.txt" 2>&1 &
  P2=$!
  PIDS+=("$P2")
  wait "$P1" "$P2" || true
  echo "  -> $OUT/cpu-by-thread.txt, $OUT/context-switch.txt"
else
  echo "  pidstat 缺失，跳过 CPU/上下文切换采集"
fi

# 可选 async-profiler（需设置 ASYNC_PROFILER_HOME 指向解压目录）
if [[ -n "${ASYNC_PROFILER_HOME:-}" && -x "$ASYNC_PROFILER_HOME/asprof" ]]; then
  "$ASYNC_PROFILER_HOME/asprof" -d "$ASPROF_DURATION" -e cpu \
    -f "$OUT/flamegraph-cpu.html" "$PID" >/dev/null 2>&1 || true
  echo "  -> $OUT/flamegraph-cpu.html"
else
  echo "  未设置 ASYNC_PROFILER_HOME，跳过火焰图（可选）"
fi
