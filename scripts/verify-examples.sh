#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ -z "${JAVA_HOME:-}" && -d /opt/java/jdk ]]; then
  export JAVA_HOME=/opt/java/jdk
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

run_mvn() {
  echo ">>> $MAVEN_BIN $*"
  "$MAVEN_BIN" -B "$@"
}

echo "== 1/4 内核构建与测试（含安装制品） =="
run_mvn -q -f "$ROOT/pom.xml" clean install

echo "== 2/4 示例工程测试 =="
run_mvn -q -f "$ROOT/examples/pom.xml" clean test

echo "== 3/4 模板工程测试 =="
run_mvn -q -f "$ROOT/examples/plugin-template/pom.xml" clean test

echo "== 4/4 示例应用运行 =="
OUTPUT="$(run_mvn -q -f "$ROOT/examples/pom.xml" exec:java)"
printf '%s\n' "$OUTPUT"
for expected in \
  "pluginsActivated=true" \
  "devices=[dev-1, dev-2]" \
  "statusBefore=telemetry:dev-1:-1:ok" \
  "setReadingAccepted=true" \
  "statusAfter=telemetry:dev-1:72:alert" \
  "telemetryRecords=1" \
  "events=[TelemetryReading[deviceId=dev-1, value=72]]" \
  "gatewayUnloaded=true" \
  "storeClosed=true" \
  "telemetryClosed=true"; do
  if ! grep -Fq -- "$expected" <<<"$OUTPUT"; then
    echo "Missing expected output: $expected" >&2
    exit 1
  fi
done

echo "All example verifications passed."
