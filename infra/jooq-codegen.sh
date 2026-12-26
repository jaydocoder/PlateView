#!/usr/bin/env bash
# 在一次性隔离 PostgreSQL 17 容器上执行全部 Flyway 迁移并生成 jOOQ 源码。
# 用法：bash infra/jooq-codegen.sh
# 说明：
#   1. 只连接本脚本启动的隔离容器，不触碰任何生产/开发数据库；
#   2. 容器使用 tmpfs 数据目录并带 plateview.test-fixture=true 标签，退出时自动删除容器与标签卷；
#   3. 生成物直接写入 server/src/main/java/com/jaydocoder/plateview/server/jooq 并纳入版本控制，
#      修改数据库迁移后需重新执行本脚本并提交生成结果。
set -euo pipefail
repo="$(cd "$(dirname "$0")/.." && pwd)"
migrations="$repo/server/src/main/resources/db/migration"
password="jooq-codegen-$$"
cid="$(docker run --detach --rm --publish 127.0.0.1::5432 \
  --tmpfs /var/lib/postgresql/data \
  --label plateview.test-fixture=true \
  --env POSTGRES_DB=plateview_codegen \
  --env POSTGRES_USER=plateview \
  --env POSTGRES_PASSWORD="$password" \
  postgres:17-alpine)"
cleanup() {
  docker rm --force "$cid" >/dev/null 2>&1 || true
  docker volume ls --filter label=plateview.test-fixture=true -q | xargs -r docker volume rm --force >/dev/null 2>&1 || true
}
trap cleanup EXIT
for _ in $(seq 1 60); do
  if docker exec "$cid" pg_isready -h 127.0.0.1 -U plateview >/dev/null 2>&1; then break; fi
  sleep 1
done
docker exec "$cid" pg_isready -h 127.0.0.1 -U plateview >/dev/null
for file in $(find "$migrations" -name '*.sql' | sort -V); do
  docker cp "$file" "$cid:/tmp/migration.sql" >/dev/null
  docker exec "$cid" psql -v ON_ERROR_STOP=1 -U plateview -d plateview_codegen -f /tmp/migration.sql >/dev/null
done
port="$(docker port "$cid" 5432/tcp | head -1 | sed 's/.*://' )"
echo "isolated postgres ready at 127.0.0.1:$port"
cd "$repo/server"
JOOQ_DB_URL="jdbc:postgresql://127.0.0.1:$port/plateview_codegen" \
JOOQ_DB_USER=plateview \
JOOQ_DB_PASSWORD="$password" \
  ./gradlew jooqCodegen --console=plain
