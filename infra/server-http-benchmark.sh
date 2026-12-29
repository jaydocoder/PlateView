#!/usr/bin/env bash
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/.." && pwd)
case ${1:-} in
    /*) mkdir -m 700 -- "$1"; output=$1 ;;
    *) printf '请提供尚不存在的绝对报告目录\n' >&2; exit 2 ;;
esac
export PLATEVIEW_HTTP_FIXTURE="$output"
export WORK_ORDER_IMAGE_DIR="$output/images"
export WECHAT_COLLECTOR_TOKEN
WECHAT_COLLECTOR_TOKEN=$(openssl rand -hex 24)
(cd "$root/web" && npm run build) > "$output/web.log" 2>&1
(cd "$root/server" && ./gradlew test --tests '*ServerHttpPerformanceFixtureTest' --rerun --console=plain) > "$output/server.log" 2>&1 &
job=$!
cleanup() {
    touch "$output/stop"
    wait "$job" || true
    rm -f -- "$output/password"
}
trap cleanup EXIT
for _ in {1..150}; do
    [[ ! -f "$output/ready" ]] || break
    kill -0 "$job" 2>/dev/null || break
    sleep 1
done
[[ -f "$output/ready" ]] || { printf '夹具未就绪，请查看 %s/server.log\n' "$output" >&2; exit 1; }
node "$root/web/benchmark-http.mjs" > "$output/result.log" 2>&1
touch "$output/stop"
wait "$job"
printf '计时汇总：%s/summary.json\n' "$output"
