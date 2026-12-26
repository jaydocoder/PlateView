#!/usr/bin/env bash
# 重新生成 docs/08-API契约.yaml：从真实服务端 OpenAPI 输出（/api.json）转换。
#
# 用法：bash infra/openapi-contract.sh
# 前提：本机有 docker 与 python3（含 PyYAML）；隔离 PostgreSQL 由测试基础设施
#       （PostgresTestDatabase.shared()，tmpfs + plateview.test-fixture 标签，进程退出即清理）自动启动。
#
# 说明：
#   1. 本文件是契约快照，不再人工维护；
#   2. 修改任何路由的 request/response schema 后必须重新执行本脚本并提交结果；
#   3. OpenApiContractDriftTest 会在 `./gradlew test` 中断言 docs/08-API契约.yaml 与
#      当前 /api.json 输出一致，防止契约与实现漂移。
set -euo pipefail
repo="$(cd "$(dirname "$0")/.." && pwd)"
tmp="${TMPDIR:-/tmp}/plateview-openapi-$$"
mkdir -p "$tmp"
trap 'rm -rf "$tmp"' EXIT

cd "$repo/server"
PLATEVIEW_OPENAPI_OUT="$tmp/api.json" \
  ./gradlew test --tests '*OpenApiContractDriftTest*' --rerun-tasks --console=plain

python3 - "$tmp/api.json" "$repo/docs/08-API契约.yaml" <<'PY'
import json, sys, yaml
api = json.load(open(sys.argv[1], encoding='utf-8'))
header = """# PlateView API 契约（由服务端 OpenAPI 实际输出生成）
#
# 本文件由 `/api.json`（io.github.smiley4:ktor-swagger-ui:4.1.7）真实输出转换而来，
# 不再人工维护。重新生成：`bash infra/openapi-contract.sh`
# （经 OpenApiContractDriftTest 导出 /api.json 后转换为 YAML）。
# 漂移门禁：OpenApiContractDriftTest 在 `./gradlew test` 中断言本文件与运行时输出一致。
# 路由权限矩阵见 docs/superpowers/rbac-route-matrix.md。
# 覆盖：全部业务路由（含 admin/schedules、admin/wechat-sync、internal/wechat、health），
# 含请求体/响应体 schema、参数与安全方案；如与运行时输出不一致，以服务端 `/api.json` 为准。
"""
body = yaml.safe_dump(api, allow_unicode=True, sort_keys=False, width=4096, default_flow_style=False)
open(sys.argv[2], 'w', encoding='utf-8').write(header + body)
print('written', sys.argv[2], 'paths', len(api['paths']), 'schemas', len(api['components']['schemas']))
PY
