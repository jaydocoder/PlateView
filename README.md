# PlateView

PlateView 是面向景区入口、巡查与车辆信息核验场景的 Android 应用及自建服务端。已登录用户可通过手动输入车牌片段，快速查询车辆归属、类别与通行信息；管理员可维护车辆档案、账号、Excel 导入批次与审计记录。

当前构建版本为 `0.3.40`（`versionCode 44`，以 `android/app/build.gradle.kts` 为准）。Android 客户端最低支持 Android 12（API 31），采用 Kotlin 与 Jetpack Compose 开发；服务端采用 Kotlin、Ktor 与 PostgreSQL。

## 核心能力

- 账号密码登录，区分普通用户与管理员角色。
- 手动输入车牌，忽略大小写、空格、中点和连字符。
- 从首个有效车牌字符开始防抖模糊匹配，候选项展示真实号牌颜色、车牌与车辆类型。
- 查询村民车辆、驻景区单位车辆、驻景区企业车辆、干部车辆与喀纳斯旅游发展股份有限公司车辆详情。
- 车辆状态支持有效、严查、已拉黑、已失效与已删除；严查车辆以黄色警戒状态提示核验三证合一及车辆、人员信息。
- 保存当前账号的本机搜索历史。
- 使用 SQLCipher Room 保存加密车辆目录快照；目录未变化时，本地完成候选与详情查询，降低弱网场景的等待时间。
- 通过目录版本在登录、页面恢复前台和联网后台任务中检查数据变化；检测到变化后原子替换本地快照。
- 自 `0.3.40` 起，GitHub 正式 APK 构建启用 `dual`：前台快速轮询与服务端事件提醒并行。普通本地构建仍默认 `legacy`，可用 `-PcatalogSyncMode=poll` 或 `dual` 覆盖。事件只触发版本对账，不携带业务数据。[同步架构](docs/06-系统架构设计.md#9-前台目录同步)
- 检测到新正式版后支持下载更新；网络中断时保留安装包断点，下次下载自动继续。
- 管理员工作台提供车辆档案、账号、Excel 导入、发布、回滚和审计查询。
- Android 管理员工作台的顶部箭头直达首页车辆查询；系统返回保留管理标签历史。微信车单详情的通行字段采用同行等高的两列布局，车牌单独展示。
- Android 底栏可直接打开微信；自 `0.3.39` 起，抖音入口默认隐藏，由超级管理员按账号开启，目标账号重新登录后生效。外部应用未安装或无法打开时留在当前页提示。查询统计入口位于「我的」，统计范围和权限不变。
- 经主管理员授权的账号可在首页按单号、车牌或微信原文查询三个工作群的车单，查看完整人员证件、来源、北京时间和关联图片；同号车单默认展示最新记录。
- Web 首页按授权显示微信采集健康汇总；状态暂时读取失败时显示「微信待确认」，不等同于采集异常。
- Ubuntu 微信采集器在桌面登录后后台启动，按游标补传文本和图片，并在本机生成缩略图与预览图，电脑关机期间的消息会在下次开机后追赶。
- Excel 导入采用预览、行级处置、确认发布与可追溯回滚流程，支持特殊后缀车牌。新增、更新、恢复和待失效记录只要尚未确认处置，都会显示冰湖绿色提示点并排在已处理记录之前；确认或跳过后提示点消失。
- Android 使用森林冰湖绿主题，默认采用静态底色和边框，不开启实时背景采样、折射或模糊。仅已验证的 Android 16 OPPO PKM110（OP5DD7L1）在硬件加速开启、非低内存且未启用省电模式时允许实时玻璃；降级不改变功能。

## 0.3.40 发布说明

- 正式 APK 开启前台快速轮询与 SSE；通知不可用时继续轮询。实际可搜索时间还受微信采集入库、网络和手机同步影响。

## 0.3.39 发布说明

- 修复车辆权限变更被误判为目录版本回退的问题；权限收窄后先使旧快照失效，再按新范围同步。
- 新增账号级底栏抖音开关，现有和新建账号默认关闭；生产部署需执行 V59 迁移。
- 精简账号编辑的数据访问文案，保留清理客户端缓存的二次确认。

## 0.3.38 发布说明

- 修复微信消息目录版本返回值读取错误，使后续写入正确取得版本并生成增量变更。已有版本为零的历史消息仍需单独修复，本次发布不自动回填。
- 修复 Android 车单与聊天目录分别对账及旧缓存升级，完善放行发送者管理、显示称呼与提示配色。
- 统一账号资料编辑，调整统计入口、底栏应用快捷入口、工作台返回和车单详情布局。
- 前台快速轮询与 SSE 保留为可选验收能力，正式构建默认使用 `legacy`，30 秒真机性能验收尚未完成。

## 工程结构

```text
PlateView/
├── android/                 Android 客户端（Compose、Hilt、Room、WorkManager）
├── server/                  Ktor REST API 与 Flyway 数据库迁移
├── collector/               基于 wx-cli 的 Ubuntu 微信车单后台采集器
├── infra/                   PostgreSQL 初始化脚本
├── deploy/                  生产部署、蓝绿切流与镜像清理脚本
├── docs/                    需求、架构、操作与部署文档
├── compose.yaml             本地开发 Docker Compose 编排
├── compose.production.yaml  生产 Docker Compose 编排
└── .github/workflows/       Android 构建与服务端自动部署工作流
```

## 角色权限

| 角色 | 功能 |
| --- | --- |
| 普通用户 | 登录、手动查询、查看车辆详情、管理本机搜索历史；经授权后可查询微信车单。 |
| 管理员 | 继承普通用户权限，并可管理车辆档案、账号、Excel 导入批次、发布回滚与审计记录。 |
| 主管理员 `admin` | 可配置用户微信车单权限并查看三个群的同步状态；自身权限不可关闭。 |

管理员界面仅是便利入口，服务端同样对管理员 API 执行角色校验。

## 本地开发

### 前置条件

- JDK 17
- Android Studio 或 Android SDK（Android 12 及以上）
- Docker 与 Docker Compose

### 启动后端

复制并填写本地环境变量文件后启动服务：

```bash
cp .env.example .env
docker compose --env-file .env up --build
```

健康检查地址：`http://127.0.0.1:8080/health`。

### 构建 Android 调试包

将 API 地址作为 Gradle 属性传入：

```bash
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug \
  -PplateviewApiBaseUrl=http://10.0.2.2:8080/
```

调试 APK 输出路径：

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

真机调试时，将地址替换为局域网开发服务器地址或开发服务器的 HTTPS 域名；不要把密码、令牌或生产数据库密码写入源码。

## 生产部署

生产服务由 PostgreSQL、Ktor API 与 Caddy 组成。API 由部署脚本管理蓝绿槽位，仅通过 Caddy 对外提供 HTTPS。

```bash
docker compose --env-file .env -f compose.production.yaml up -d
```

服务端代码推送到 `main` 后，GitHub Actions 仅在服务端、生产编排、部署脚本或部署工作流发生变化时触发。GitHub 托管运行器先执行服务端测试，再通过 Buildx 构建镜像并推送到 GHCR；服务器只拉取指定提交的不可变镜像摘要，不再运行 Gradle、Kotlin 或 Docker 镜像构建。

部署前会检查磁盘、可用内存、交换空间、一分钟负载、当前 API 与公网健康状态。只有新增或恢复数据库迁移文件时才额外执行发布前备份；每日完整备份由低优先级 systemd 定时器负责。候选 API、PostgreSQL 和 Caddy 均有 CPU、内存与进程数上限，通过 Flyway 和健康检查后才由 Caddy 平滑切流。失败时保留旧服务并保存候选容器日志。

首次部署需要配置 `DEPLOY_SSH_KEY`、`DEPLOY_KNOWN_HOSTS`、`DEPLOY_HOST`、`DEPLOY_USER` 和 `DEPLOY_PORT` Secrets。完整初始化、蓝绿切换、备份恢复、回滚和排障步骤见：[部署运行手册](docs/12-部署运行手册.md)。

## APK 获取与发布

`main` 分支每次推送会自动执行 Android 单元测试、静态检查并上传调试 APK 工件。

推送形如 `v0.3.15` 的版本标签会额外执行正式签名构建，并在 GitHub 发行版中上传 `arm64-v8a`、`armeabi-v7a` 和 `universal` 三个 APK。服务器由 `root` 一次性安装 `plateview-update-mirror.timer` 后，每五分钟主动检查 GitHub Release，分别断点续传三个架构 APK，校验 SHA-256 后原子更新服务器镜像与 `latest.json`。客户端按设备架构选择 APK，GitHub 不可用或中途下载失败时，会复用同架构未完成文件并从服务器镜像继续断点下载。

本次构建版本为 `0.3.40`（`versionCode 44`）。正式 APK 发布后可在 [GitHub Releases](https://github.com/jaydocoder/PlateView/releases) 下载。

## 文档索引

- [需求规格说明书](docs/01-需求规格说明书.md)
- [交互与 UI 规范](docs/05-交互与UI规范.md)
- [数据库设计](docs/07-数据库设计.md)
- [Android 开发规范](docs/11-Android开发规范.md)
- [管理员操作手册](docs/13-管理员操作手册.md)
- [用户操作手册](docs/14-用户操作手册.md)
- [部署运行手册](docs/12-部署运行手册.md)
- [Android 加密车辆缓存与目录版本同步 ADR](docs/ADR/ADR-006-Android加密车辆缓存与目录版本同步.md)

## 验证命令

```bash
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

服务端验证命令：

```bash
cd server
./gradlew test
```

服务端 SQL 性能对比使用本机隔离 PostgreSQL 和合成数据，从仓库根目录运行 `bash infra/server-query-benchmark.sh`。执行计划采样及指标口径见[测试与验收计划](docs/09-测试与验收计划.md#服务端查询基准)。
