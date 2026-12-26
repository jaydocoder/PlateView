# PlateView RBAC 与请求 ID 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 PlateView 服务端授权收敛为 USER/ADMIN/SUPER_ADMIN 三个基础角色加可审计用户 ALLOW/DENY 覆盖，并验证 PostgreSQL sequence 号段 requestId 与独立 W3C traceId。

**Architecture:** 先建立数据库授权 schema、权限目录和唯一授权解析服务，再按功能替换散落 SQL 检查；旧字段兼容期保留并生成新旧判定差异报告，差异未解释前禁止切换。请求 ID 使用 PostgreSQL 原子号段分配和进程内原子游标，traceId 独立生成/传播；不保证多个实例的数字 requestId 全局严格时序排序。

**Tech Stack:** Kotlin 2.1.21、Ktor 3.1.3、PostgreSQL、HikariCP 6.3.0、Flyway 11.7.2、Kotlin Test、现有 Logback 1.5.18。

**Spec:** `docs/superpowers/specs/2026-12-26-plateview-rbac-request-id-design.md`

## Global Constraints

- 保持 Ktor 3.1.3、PostgreSQL、HikariCP、Flyway、现有 JWT 和客户端 `X-Request-ID` 兼容契约。
- 不调整 Android 本地缓存、微信采集同步架构或服务器部署。
- 每用户一个基础角色；用户覆盖仅为 `ALLOW` 或 `DENY`，且 `DENY` 优先；默认拒绝。
- `DISABLED` 用户无权限；角色/权限变更须立即使旧授权失效。
- 排班权限仍需满足启用的 `schedule_participants` 关系；车辆数据继续应用领域过滤和字段脱敏。
- `update_policy` 不属于授权；旧权限字段在兼容期保留并从新模型派生响应。
- 生产数据映射必须先统计并生成差异报告；未解释差异禁止切换；本计划不自动迁移生产数据。
- requestId 只用于日志关联，不是凭证或业务主键；号段可跳号，跨实例不保证全局按时间严格递增。
- 已领取的 requestId 号段不得被其他实例复用；号段耗尽且数据库不可用时不得退回到可能重复的数字生成方式。实际分配 SQL 与 sequence CACHE 策略须先由隔离 PostgreSQL POC 验证。
- 不引入外部授权服务、策略引擎、MQ 或第二套 ORM。

## Review Focus

- 用户 DENY 是否确实覆盖角色 ALLOW：由授权解析服务测试覆盖。
- `SUPER_ADMIN` 最后一个账号的并发降级/停用竞态：由真实 PostgreSQL 集成测试验证锁与事务。
- 旧管理员非 admin 账号权限被静默丢失或扩张：由逐用户对照报告测试与切换门禁覆盖。
- 多实例号段耗尽、重启和领取失败是否重复：由并发领取及分配器生命周期测试覆盖。
- 合法客户端 `X-Request-ID` 是否与服务端 requestId/traceId 混淆：由 Ktor 请求上下文测试覆盖。

---

## 文件结构与职责

- `server/src/main/resources/db/migration/V{latest+1}__create_rbac_schema.sql`：版本号先读取 migration 目录最高版本后顺延；仅新增授权表、外键、唯一约束和种子目录，不改旧字段。
- `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationModels.kt`：定义稳定 permission code、role、effect 与决策来源类型。
- `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationRepository.kt`：JDBC 查询/事务写入角色和用户覆盖、锁定主管理员目标、递增 auth_version。
- `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationService.kt`：提供唯一服务端授权判定入口。
- `server/src/main/kotlin/com/jaydocoder/plateview/server/admin/AdminManagementService.kt`、`AdminManagementFeature.kt`：增加仅 SUPER_ADMIN 可用的角色/用户覆盖管理接口。
- `server/src/main/kotlin/com/jaydocoder/plateview/server/infrastructure/web/RequestIdRangeAllocator.kt`：隔离实现号段领取和进程内原子消费；先用 PostgreSQL 集成测试证明重启不重用，再确定 sequence 或原子号段表。
- `server/src/main/kotlin/com/jaydocoder/plateview/server/infrastructure/web/RequestContext.kt`、`RequestObservability.kt`：拆分 requestId/traceId，按 Ktor 协程请求上下文传播并 finally 清理。
- `server/src/test/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationServiceTest.kt`、`AuthorizationRepositoryIntegrationTest.kt`：新增纯判定单测和真实 PostgreSQL 集成测试；若仓库无集成测试运行器，Task 2 先新增隔离启动方式。
- `server/src/test/kotlin/com/jaydocoder/plateview/server/infrastructure/web/RequestIdRangeAllocatorTest.kt`、`RequestContextTest.kt`：验证并发唯一性、边界、重启不复用、请求头兼容与 traceId。
- `docs/07-数据库设计.md`、`docs/08-API契约.yaml`、相关管理端文档：在接口稳定且兼容策略测试通过后更新。

## Task 1: 全路由权限清单与角色矩阵基线

**Files:**
- Modify: `docs/superpowers/plans/2026-12-26-plateview-rbac-request-id.md`
- Reference: `server/src/main/kotlin/com/jaydocoder/plateview/server/admin/AdminManagementFeature.kt`
- Reference: `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthFeature.kt`
- Reference: `server/src/main/kotlin/com/jaydocoder/plateview/server/schedule/ScheduleFeature.kt`
- Reference: `server/src/main/kotlin/com/jaydocoder/plateview/server/workorder/WorkOrderFeature.kt`
- Reference: `server/src/main/kotlin/com/jaydocoder/plateview/server/vehicle/VehicleQueryFeature.kt`
- Reference: `server/src/main/kotlin/com/jaydocoder/plateview/server/statistics/VehicleStatisticsFeature.kt`
- Test: `web/playwright/account-permissions.pw.ts`
- Test: `web/playwright/dock-permissions.pw.ts`
- Test: `web/playwright/rebuild-permissions.pw.ts`

**Interfaces:**
- Produces: 路由 → permission code → 角色默认授权 → 领域约束的清单；明确 USER/ADMIN/SUPER_ADMIN 初始矩阵。

- [ ] **Step 1: 建立路由矩阵测试数据**：列出所有受保护路由和预期权限点，标记只需 ADMIN、只需 SUPER_ADMIN、带领域二次约束三类。
- [ ] **Step 2: 核对现有管理员行为**：特别盘点所有非 `admin` 的 ACTIVE ADMIN 可能已拥有的能力；不能仅凭用户名确定角色迁移。
- [ ] **Step 3: 加入角色矩阵验收表**：USER 不可访问 `/admin`；ADMIN 可进入常规工作台、读取账号基础列表，但不得改角色/权限覆盖、执行微信重构、查看全员统计或管理客户端策略；SUPER_ADMIN 默认拥有这些高危权限，但其自己的显式 DENY 仍生效；不能因此移除其最后一个 SUPER_ADMIN 基础角色。
- [ ] **Step 4: 运行现有权限 UI 测试**：记录命令与结果，不更改产品行为。

## Task 2: 新授权 schema 与目录种子

**Files:**
- Create: `server/src/main/resources/db/migration/V{当前最高版本+1}__create_rbac_schema.sql`
- Modify: `docs/07-数据库设计.md`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationRepositoryIntegrationTest.kt`
- Create if no existing integration fixture: `server/src/test/kotlin/com/jaydocoder/plateview/server/auth/PostgresTestDatabase.kt`（只启动隔离临时 PostgreSQL，不读取 `.env`/生产连接）

**Interfaces:**
- Tables: `permissions(code PK, description, category)`、`roles(code PK, is_system_role)`、`role_permissions(role_code, permission_code)`、`user_roles(user_id UNIQUE, role_code)`、`user_permission_overrides(user_id, permission_code, effect, changed_by, changed_at)`。
- Effect 取值仅 `ALLOW` / `DENY`；用户覆盖 `(user_id, permission_code)` 唯一；外键引用 users/permissions/roles。

- [ ] **Step 1: 先列出 migration 最高版本**：运行 `find server/src/main/resources/db/migration -maxdepth 1 -name 'V*.sql' -printf '%f\n' | sort -V | tail -1`，新 migration 使用其版本号加一；并确认隔离 PostgreSQL 测试实例启动命令。
- [ ] **Step 2: 写 migration integration test**：在隔离空 PostgreSQL 上运行 Flyway 至新版本，断言表、约束、唯一索引和权限目录种子存在。
- [ ] **Step 3: 执行测试确认失败**：`cd server && ./gradlew test --tests '*AuthorizationRepositoryIntegrationTest'`。
- [ ] **Step 4: 写 expand-only migration**：不删除或改写旧布尔字段；种入稳定权限代码及三个系统角色，不猜测现存用户映射。
- [ ] **Step 5: 重跑 migration test**：断言重复迁移安全、非法 effect 被拒绝、重复用户覆盖被拒绝。
- [ ] **Step 6: 更新数据库设计文档**：解释唯一基础角色、覆盖效应和旧字段兼容期。

## Task 3: AuthorizationService 与用户覆盖 CRUD/审计

**Files:**
- Create: `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationModels.kt`
- Create: `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationRepository.kt`
- Create: `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationService.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/admin/AdminManagementService.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/admin/AdminManagementFeature.kt`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationServiceTest.kt`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationRepositoryIntegrationTest.kt`

**Interfaces:**
- `data class PermissionDecision(val userId: Long, val code: PermissionCode, val allowed: Boolean, val source: GrantSource)`。
- `enum class PermissionEffect { ALLOW, DENY }`。
- `AuthorizationService.hasPermission(userId: Long, code: PermissionCode): Boolean`。
- `AuthorizationService.requirePermission(userId: Long, code: PermissionCode)`：拒绝时抛 `AuthorizationDeniedException(userId: Long, code: PermissionCode)`；Ktor StatusPages 将其映射为 403 与统一错误 body。
- `AuthorizationService.setUserOverride(actorId: Long, targetUserId: Long, code: PermissionCode, effect: PermissionEffect?)`：`null` 表示移除覆盖；仅 SUPER_ADMIN 可调用并审计。

- [ ] **Step 1: 写权限计算单测**：停用拒绝、DENY 覆盖角色 ALLOW、ALLOW 仅在无 DENY 时生效、无匹配默认拒绝、未知 permission code 拒绝。
- [ ] **Step 2: 运行测试确认失败**：执行 AuthorizationServiceTest。
- [ ] **Step 3: 实现 repository/service**：所有 SQL 参数化；变更在事务中写入权限审计并递增目标用户 auth_version。
- [ ] **Step 4: 写主管理员保护集成测试**：ADMIN 无权改覆盖；不能自我降级/停用；不能移除最后一个 ACTIVE SUPER_ADMIN；双连接并发操作最多允许保留一个被撤销、至少一个仍 active。
- [ ] **Step 5: 实现管理 API**：新增只允许 SUPER_ADMIN 访问的用户角色与权限覆盖读写端点；请求只接受 permission code/effect，不接受客户端声称的授权来源。
- [ ] **Step 6: 验证端点错误响应和审计**：检查 403、统一错误 body、审计 actor/target/code/old/new/request ID。

## Task 4: 用户默认角色与权限兼容投影

**Files:**
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthFeature.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/admin/AdminManagementService.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/client/CatalogStateService.kt`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/auth/AuthFeatureTest.kt`
- Test: `web/playwright/account-permissions.pw.ts`

**Interfaces:**
- `AuthorizationService.effectivePermissions(userId: Long): Set<PermissionCode>` 用于响应投影和服务端策略，不把客户端 claims 当最终授权真相。
- 旧 API 字段由权限计算派生；旧写请求按当前端点的服务端权限边界处理，经兼容适配层转换为用户覆盖，不保留第二套真值。不得仅因迁移而收紧既有客户端可用操作；若旧客户端能够修改该字段，先核对其操作者授权与目标用户范围，再制定明确兼容/弃用期限。

- [ ] **Step 1: 写登录/refresh/profile 测试**：权限变化后旧 access token 通过 auth_version 被拒绝；兼容响应布尔字段等于有效权限投影。
- [ ] **Step 2: 运行测试确认失败**。
- [ ] **Step 3: 接入授权加载**：登录、刷新和 profile 响应读取新模型；禁用用户立即拒绝。
- [ ] **Step 4: 保留兼容 API**：旧布尔字段继续输出派生值；旧字段写入只转译成明确 override，不双写字段作为第二真值。
- [ ] **Step 5: 运行 server auth tests 与既有 web account permission test**。

## Task 5: 生成旧数据差异报告并设置切换门禁

**Files:**
- Create: `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationMigrationReport.kt`
- Create: `server/src/test/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationMigrationReportTest.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/auth/AuthorizationService.kt`
- Modify: `docs/07-数据库设计.md`

**Interfaces:**
- `data class AuthorizationDiff(userId: Long, permissionCode: PermissionCode, legacyAllowed: Boolean, newAllowed: Boolean)`。
- `AuthorizationMigrationReport.compareLegacyAndNew(dataSource): List<AuthorizationDiff>` 只读，不修改用户和授权数据。

- [ ] **Step 1: 写 diff 测试数据**：用人工构造的代表性样本覆盖 USER/ADMIN、四个旧开关边界组合、admin 特例、schedule participant 启用/禁用、用户 DISABLED；真实数据库组合不假设由样本穷举，必须由运行时只读扫描全部记录。
- [ ] **Step 2: 验证差异被精确报告**：每条含 user id、permission code、旧/新结果；不包含密码或个人资料。
- [ ] **Step 3: 实现只读对照**：候选映射逐项核验；未映射组合保留为差异，不自动补 ALLOW/DENY。
- [ ] **Step 4: 建立切换门禁**：任意未解释差异非零时拒绝启用新授权模式；不提供绕过参数。
- [ ] **Step 5: 在本地旧库只读生成报告**：人工确认后才可进入下一功能切换；不得自动更新旧生产数据。

## Task 6: 分批替换路由授权检查

**Files:**
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/admin/AdminManagementFeature.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/schedule/ScheduleFeature.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/workorder/WorkOrderFeature.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/vehicle/VehicleQueryFeature.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/statistics/VehicleStatisticsFeature.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/client/ClientPolicyFeature.kt`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/admin/AdminManagementValidationTest.kt`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/vehicle/VehicleAccessScopeTest.kt`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/statistics/StatisticsAccessPolicyTest.kt`
- Test: `web/playwright/rebuild-permissions.pw.ts`

**Interfaces:** 每个 route/service 只调用 `AuthorizationService.requirePermission(actorId, PermissionCode.X)`；业务条件仍在本模块执行。所有 SUPER_ADMIN 能力须使用专属权限点，不再查询用户名 `admin`。

- [ ] **Step 1: 先给每类敏感路由增加失败测试**：USER 被 admin 路由拒绝；ADMIN 被 workorder.rebuild 与 statistics.read_all 拒绝；SUPER_ADMIN 允许；旧 field DENY 覆盖 role grant；排班参与者禁用仍拒绝。
- [ ] **Step 2: 逐模块替换**：先只读车辆/统计，再普通管理，再排班/工单/客户端策略；每个模块单独运行对应测试。
- [ ] **Step 3: 对照检查所有旧用户名 SQL**：搜索 `username = 'admin'` 和四个旧布尔字段的授权最终判断；兼容投影/迁移报告以外不得保留最终授权判断。
- [ ] **Step 4: 运行 Web 权限测试**：`account-permissions.pw.ts`、`dock-permissions.pw.ts`、`rebuild-permissions.pw.ts`。

## Task 7: PostgreSQL sequence 号段 requestId 与 W3C traceId POC/接入

**Files:**
- Create: `server/src/main/kotlin/com/jaydocoder/plateview/server/infrastructure/web/RequestIdRangeAllocator.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/infrastructure/web/RequestContext.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/infrastructure/web/RequestObservability.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/infrastructure/web/ErrorHandling.kt`
- Modify: `server/src/main/kotlin/com/jaydocoder/plateview/server/infrastructure/web/SentryConfiguration.kt`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/infrastructure/web/RequestIdRangeAllocatorTest.kt`
- Test: `server/src/test/kotlin/com/jaydocoder/plateview/server/infrastructure/web/RequestContextTest.kt`

**Interfaces:**
- `interface RequestIdAllocator { fun nextId(): Long }`。
- `class PostgresRangeRequestIdAllocator(dataSource: DataSource, blockSize: Long)` 在构造时/耗尽时原子领取不重叠号段，以 JVM 原子游标分配。
- `data class RequestContext(requestId: Long, traceId: String, clientRequestId: String?)`。
- sequence 号段表/sequence 的 SQL 由隔离 PostgreSQL integration test 定义和验证；不得连接生产数据库做 POC。

- [ ] **Step 1: 写 allocator 单测**：并发线程发号唯一；号段边界正确；领取失败明确失败；未用完号段重启后不复用；耗尽领取新段。
- [ ] **Step 2: 用独立 PostgreSQL 集成测试验证多 allocator 号段不重叠**：至少两个独立 DataSource/allocator 并发领取；进程 allocator 重建后拿到后续段。
- [ ] **Step 3: POC 比较数据库 sequence 与原子号段表**：在隔离 PostgreSQL 上领取号段并模拟应用异常重启/数据库重启；证明任何已发 ID 不会重新发出。只选通过该不变量验证的方式；两者皆不能证明时停止并报告，不接入生产代码。
- [ ] **Step 4: 实现 W3C traceparent 校验**：拒绝全零/非法长度/非法十六进制 traceId；缺失时生成 16-byte 随机 traceId。
- [ ] **Step 5: 保留 CallId header 契约**：合法客户端值仍原样回传；非法/过长值不影响内部 requestId/traceId；日志和错误 body 分开呈现 ID 字段。
- [ ] **Step 6: 并发/挂起测试**：多个 Ktor 请求交错挂起后 requestId、traceId 不串号；finally 清理上下文；Sentry tag 分别写入两种 ID。

## Task 8: 综合验证与旧字段退役门槛

**Files:**
- Modify: `docs/07-数据库设计.md`
- Modify: API/运维文档
- Test: server 全量单元/集成测试与 Web 权限测试

- [x] **Step 1: 跑服务端全量验证**：`cd server && ./gradlew clean test`，确认 PostgreSQL integration profile 实际执行（2026-12-26：28 suites / 130 tests / 0 failures）。
- [x] **Step 2: 跑 Web 权限测试**：USER/ADMIN/SUPER_ADMIN、ALLOW/DENY、失效 token、普通管理员高危 API 拒绝；移动端与桌面端合计 20 passed。
- [ ] **Step 3: 复核迁移差异报告**：本地只读报告已实现并通过测试；生产逐用户差异审批仍待用户确认；未审批前不得启用生产新授权模式。
- [x] **Step 4: 检查残留判断**：旧 admin username 分支仅剩初始化/兼容边界；旧布尔字段保留兼容投影与迁移报告。生产退役仍需 contract migration 审批。
- [ ] **Step 5: 退役字段另立切换**：客户端版本兼容确认、生产备份与回滚方案审核后，才新增 contract migration 删除旧列；该破坏性操作不与早期阶段合并。
- [x] **Step 6: 最终回归**：Gradle test、Web 权限测试、请求标识契约测试、请求日志字段/协程隔离测试、隔离 PostgreSQL migration 测试全部通过；记录确切命令和结果。

## 回滚与停止条件

- 新授权 migration 的版本取实施时仓库最高版本号加一；初期只新增 schema，回滚服务版本时旧字段仍在。
- 用户授权切换由 feature/config gate 控制；发现任何未解释权限差异、授权缓存失效问题或超级管理员保护竞态时，停止切换并回退服务端到旧授权路径。
- 不对生产库运行实验 migration；真实数据迁移先备份并只读生成差异报告，由用户确认映射后才执行回填。
- requestId allocator 在数据库故障、号段耗尽或时钟/事务语义无法验证时不发布；保留旧 UUID/CallId 路径，直到 POC 通过。
- 删除旧列、改变客户端响应字段、生产部署或 Docker daemon 全局配置均需单独审批。
