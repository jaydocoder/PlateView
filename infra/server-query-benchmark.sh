#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
export PLATEVIEW_QUERY_BENCH=1
export PLATEVIEW_QUERY_BENCH_REVISION=$(git -C "$root" rev-parse --short HEAD)
printf '处理器：%s；逻辑核心：%s\n' "$(uname -m)" "$(getconf _NPROCESSORS_ONLN)"
cd "$root/server"
./gradlew test --tests '*ServerQueryBenchmarkTest' --rerun-tasks --console=plain
