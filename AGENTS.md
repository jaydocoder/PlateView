# Docker 与 Gradle 下载

- Docker/BuildKit 在构建镜像时下载 Gradle 分发包、Gradle 插件或 Maven 依赖，必须显式使用本机混合代理，不得仅依赖透明代理。
- 代理变量只允许作用于当前构建命令，禁止写入 Dockerfile、镜像层、项目配置或全局环境。构建命令使用：

```bash
HTTP_PROXY=http://127.0.0.1:7890 \
HTTPS_PROXY=http://127.0.0.1:7890 \
ALL_PROXY=socks5://127.0.0.1:7890 \
  docker build --network host \
    --build-arg HTTP_PROXY=http://127.0.0.1:7890 \
    --build-arg HTTPS_PROXY=http://127.0.0.1:7890 \
    --build-arg ALL_PROXY=socks5://127.0.0.1:7890 \
    -t <镜像名> <构建目录>
```

- 通过该方式完成镜像构建后，使用 `docker compose --env-file .env up -d --no-build` 启动服务，避免 Compose 再次触发未注入代理的构建。

# 发布纪律（用户明确要求）

- 改代码只在**本地**进行；本地测试全部通过后，才允许提交并推送 GitHub，由 CI 自动部署到生产。
- **不允许**为了验证或修 bug 频繁直接连生产服务器改代码、改配置或改数据库。
- 连接到生产服务器（如 `ssh qiniuyun`）只用于**只读排查**，或用户**明确要求**的一次性运维操作（例如本次授权的 RBAC 数据写入）；不得作为常规改动流程。
- 本地验证顺序：`cd server && ./gradlew clean test --console=plain` → `git diff --check` → 提交 → `git push origin main`（触发 CI 部署）→ 验证生产。
