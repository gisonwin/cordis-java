#!/usr/bin/env bash
# cordis-java 分层 Benchmark 一键入口。
# 支持 JMH L1、四层压测、独立进程 gRPC 视角、系统级采集、长稳与门禁对比。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ -z "${JAVA_HOME:-}" && -d /opt/java/jdk ]]; then
  export JAVA_HOME=/opt/java/jdk
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi
if [[ -z "${MAVEN_BIN:-}" ]]; then
  if [[ -x "$ROOT/mvnw" ]]; then
    MAVEN_BIN="$ROOT/mvnw"
  elif [[ -x /opt/maven/bin/mvn ]]; then
    MAVEN_BIN=/opt/maven/bin/mvn
  else
    MAVEN_BIN="mvn"
  fi
fi
MVN_OFFLINE="${MVN_OFFLINE--o}"

THREADS="${THREADS:-16}"
WARMUP="${WARMUP:-2}"
MEASURE="${MEASURE:-5}"
CYCLES="${CYCLES:-100}"
REPEATS="${REPEATS:-3}"
LAYER="${LAYER:-all}"
OUT="${OUT:-docs/evidence/benchmark/report.json}"
JMH_OUT="${JMH_OUT:-docs/evidence/benchmark/jmh-l1.json}"
PYTHON="${PYTHON:-python3}"
BENCH_CP="$ROOT/benchmark/target/classes"
cd "$ROOT"
OUT_DIR="$(dirname "$OUT")"
mkdir -p "$OUT_DIR"

# 固定 JVM 参数，便于结果复现（可按机器规格覆盖 JVM_OPTS）
GC_LOG="${GC_LOG:-$OUT_DIR/gc.log}"
GC_SUMMARY="$OUT_DIR/gc-summary.json"
JVM_OPTS="${JVM_OPTS:--Xms1g -Xmx1g -XX:MaxMetaspaceSize=512m -XX:+UseG1GC -Xlog:gc*:file=$GC_LOG:time,level,tags}"
EXTRA_ARGS=()

# 按进程隔离临时文件，避免同一机器上并发运行互相覆盖
TMP_PREFIX="/tmp/cordis-bench-$$"
CP_FILE="$TMP_PREFIX.cp.txt"
PORT_FILE="$TMP_PREFIX.port"
GRPC_LOG="$TMP_PREFIX-grpc.log"
SYS_LOG="$TMP_PREFIX-sys.log"

GRPC_PID=""
BENCH_PID=""
MON_PID=""
cleanup() {
  if [[ -n "${MON_PID:-}" ]]; then
    kill -TERM "$MON_PID" 2>/dev/null || true
  fi
  if [[ -n "${BENCH_PID:-}" ]]; then
    kill -TERM "$BENCH_PID" 2>/dev/null || true
  fi
  if [[ -n "${GRPC_PID:-}" ]]; then
    kill -TERM "$GRPC_PID" 2>/dev/null || true
  fi
  rm -f "$CP_FILE" "$PORT_FILE" "$GRPC_LOG" "$SYS_LOG"
}
# 在任何子进程启动前登记清理；信号经 EXIT 统一收敛
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# 环境隔离：taskset 绑核（可选，如 CPU_CORES=0-3）
if [[ -n "${CPU_CORES:-}" ]] && command -v taskset >/dev/null 2>&1; then
  BIND="taskset -c $CPU_CORES"
else
  BIND=""
fi
if [[ -n "${ULIMIT_NOFILE:-}" ]]; then
  ulimit -n "$ULIMIT_NOFILE"
fi

echo "== 0/5 环境预检 =="
echo "  JDK: $(java -version 2>&1 | head -1)"
echo "  CPU 核数: $(nproc) 绑核: ${CPU_CORES:-未设置}"
echo "  ulimit -n: $(ulimit -n)"
echo "  ASYNC_PROFILER_HOME: ${ASYNC_PROFILER_HOME:-未设置（火焰图可选）}"

echo "== 1/5 构建并安装内核制品 =="
"$MAVEN_BIN" -q $MVN_OFFLINE -f "$ROOT/pom.xml" -DskipTests install

echo "== 2/5 编译 benchmark 模块（含 JMH 注解处理） =="
"$MAVEN_BIN" -q $MVN_OFFLINE -f "$ROOT/benchmark/pom.xml" clean compile
"$MAVEN_BIN" -q $MVN_OFFLINE -f "$ROOT/benchmark/pom.xml" dependency:build-classpath \
  -Dmdep.outputFile="$CP_FILE"
FULL_CP="$BENCH_CP:$(cat "$CP_FILE")"

# 独立进程 gRPC 后端（跨进程/跨机视角）
if [[ -n "${REMOTE_TARGET:-}" ]]; then
  EXTRA_ARGS+=(--remote-target "$REMOTE_TARGET")
elif [[ "${START_GRPC_BACKEND:-0}" == "1" ]]; then
  rm -f "$PORT_FILE"
  java -cp "$FULL_CP" com.cordis.bench.GrpcServerMain 0 "$PORT_FILE" >"$GRPC_LOG" 2>&1 &
  GRPC_PID=$!
  for _ in $(seq 1 50); do
    [[ -s "$PORT_FILE" ]] && break
    sleep 0.1
  done
  if [[ ! -s "$PORT_FILE" ]]; then
    echo "独立 gRPC 后端启动失败（见 $GRPC_LOG）" >&2
    exit 1
  fi
  REMOTE_TARGET="127.0.0.1:$(cat "$PORT_FILE")"
  EXTRA_ARGS+=(--remote-target "$REMOTE_TARGET")
  echo "  独立 gRPC 后端已启动: $REMOTE_TARGET (pid=$GRPC_PID)"
fi

# JMH L1（fork 隔离、置信区间）；独立 java -cp，保证 fork 子进程 classpath 完整
echo "== 3/5 JMH L1 微基准（fork/预热/Blackhole/99.9% CI） =="
if [[ "$LAYER" == "all" || "$LAYER" == "jmh" || "$LAYER" == "l1" ]]; then
  java ${JMH_WARMUP:+-Djmh.warmup=$JMH_WARMUP} ${JMH_MEASURE:+-Djmh.measure=$JMH_MEASURE} \
    ${JMH_FORKS:+-Djmh.forks=$JMH_FORKS} ${JMH_THREADS:+-Djmh.threads=$JMH_THREADS} \
    -cp "$FULL_CP" com.cordis.bench.JmhL1 "$JMH_OUT"
fi
if [[ "$LAYER" == "jmh" ]]; then
  echo "== 完成，JMH 报告：$JMH_OUT =="
  exit 0
fi

echo "== 4/5 分层压测 (layer=$LAYER threads=$THREADS warmup=${WARMUP}s measure=${MEASURE}s repeats=$REPEATS cycles=$CYCLES) =="
BENCH_ARGS=(--layer "$LAYER" --threads "$THREADS" --warmup "$WARMUP" --measure "$MEASURE"
  --cycles "$CYCLES" --repeats "$REPEATS" --out "$OUT" --jmh-out "$JMH_OUT")
if [[ ${#EXTRA_ARGS[@]} -gt 0 ]]; then
  BENCH_ARGS+=("${EXTRA_ARGS[@]}")
fi
if [[ "${ENDURANCE:-0}" == "1" ]]; then
  BENCH_ARGS+=(--endurance)
fi
rm -f "$GC_LOG"

# 后台启动压测 JVM，使系统级采集针对真实 JVM PID
$BIND java $JVM_OPTS -cp "$FULL_CP" com.cordis.bench.BenchmarkMain "${BENCH_ARGS[@]}" &
BENCH_PID=$!

# 系统级指标采集（pidstat CPU/上下文切换 + 可选火焰图）
if [[ "${COLLECT_SYSTEM:-0}" == "1" ]] && command -v pidstat >/dev/null 2>&1; then
  # 按实际场景预算估算：L1(7)+L2(矩阵 6 + 菱形 1 + 阶梯 5*repeats + 分发 4)+L3(4)，另加 60s 余量
  EST_SEC=$(( (WARMUP + MEASURE) * (7 + 6 + 1 + 5 * REPEATS + 4 + 4) + 60 ))
  ASPROF_DURATION="${ASPROF_DURATION:-$EST_SEC}" \
    "$ROOT/scripts/collect-system-metrics.sh" "$BENCH_PID" "$OUT_DIR/system" >"$SYS_LOG" 2>&1 &
  MON_PID=$!
fi

BENCH_RC=0
wait "$BENCH_PID" || BENCH_RC=$?
BENCH_PID=""
if [[ -n "$MON_PID" ]]; then
  kill -TERM "$MON_PID" 2>/dev/null || true
  wait "$MON_PID" 2>/dev/null || true
  MON_PID=""
  cat "$SYS_LOG" 2>/dev/null || true
fi
if [[ "$BENCH_RC" -ne 0 ]]; then
  echo "压测进程退出码：$BENCH_RC" >&2
  exit "$BENCH_RC"
fi

# GC 日志解析
if [[ -f "$GC_LOG" ]] && "$PYTHON" -c "import json" >/dev/null 2>&1; then
  echo "== GC 停顿汇总 =="
  "$PYTHON" "$ROOT/scripts/parse-gc-log.py" "$GC_LOG" "$GC_SUMMARY"
fi

# 图表
echo "== 5/5 生成图表 =="
if "$PYTHON" -c "import matplotlib" >/dev/null 2>&1; then
  "$PYTHON" "$ROOT/benchmark/plot.py" "$OUT" "$OUT_DIR" "$JMH_OUT"
else
  echo "  跳过：未找到 matplotlib（可 pip install matplotlib 或设置 PYTHON）"
fi

# 根据报告数据生成 REPORT.md（显式传入实际输出文件路径，兼容自定义 OUT/JMH_OUT）
if [[ -f "$OUT" ]]; then
  echo "== 生成 REPORT.md =="
  "$PYTHON" "$ROOT/scripts/render-report.py" --report "$OUT" --jmh "$JMH_OUT" \
    --gc "$GC_SUMMARY" --out "$OUT_DIR/REPORT.md"
fi

# 回归门禁（可选，与基线对比；可选 THRESHOLDS / BASELINE_JMH_REPORT）
if [[ -n "${BASELINE_REPORT:-}" ]]; then
  echo "== 性能回归门禁 =="
  GATE_ARGS=("$BASELINE_REPORT" "$OUT")
  if [[ -n "${THRESHOLDS:-}" ]]; then
    GATE_ARGS+=("$THRESHOLDS")
  fi
  if [[ -n "${BASELINE_JMH_REPORT:-}" ]]; then
    GATE_ARGS+=(--jmh-baseline "$BASELINE_JMH_REPORT" --jmh-current "$JMH_OUT")
  fi
  "$PYTHON" "$ROOT/scripts/compare-benchmark.py" "${GATE_ARGS[@]}"
fi

echo "== 完成，报告：$OUT =="
