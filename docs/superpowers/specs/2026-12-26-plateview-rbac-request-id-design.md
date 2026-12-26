# PlateView 权限系统与请求标识设计规格

## 状态与范围

- 状态：已采纳，按当前实现同步更新。
- 本文定义服务端授权、请求关联 ID、jOOQ 迁移、JSON 观测和 OpenAPI 接入的当前设计。
- 保持 Ktor 3.1.3、PostgreSQL、HikariCP、Flyway、现有 JWT 和客户端 `X-Request-ID` 兼容契约。
- 不调整 Android 本地缓存、微信采集同步架构或服务器部署方式。
- 生产 contract migration 仍需独立审批，不在本文默认授权范围内。

## 已确认的设计决策

1. 每个用户有且仅有一个基础角色：`USER`、`ADMIN`、`SUPER_ADMIN`。
2. `SUPER_ADMIN` 可为单个账号增加或限制权限；用户级覆盖使用显式 `ALLOW` / `DENY`，`DENY` 优先于角色继承权限。
3. `ADMIN` 保留常规管理工作台能力；账号权限管理、微信重构、全员统计等高危能力由权限点和显式角色授权控制。
4. 内部 `requestId` 采用 PostgreSQL sequence/号段分配接口和 W3C 128 位 `traceId`；号段可跳号，不保证跨实例按请求时间严格排序。
5. 数据库访问统一使用 jOOQ 3.19.18；服务端不新增手写 JDBC SQL，codegen 只连接隔离 PostgreSQL。
6. JSON 日志、MDC、Sentry 标签和 OpenAPI/Swagger 均以当前实现为基线。

## 当前实现边界

- 旧字段 `schedule_access_enabled`、`wechat_work_order_access_enabled`、`other_long_term_access_enabled`、`resident_remarks_access_enabled` 保留兼容期兼容列；响应字段由有效权限投影，不能直接作为最终授权真值。
- `update_policy` 是客户端更新策略，不属于授权。
- 排班权限还依赖启用的 `schedule_participants` 关系；`schedule.read` 不能替代参与者关系检查。
- 车辆列表和详情继续执行车辆分类、状态、长期车辆/居民备注权限和字段脱敏。
- 数据库当前迁移到 V55；生产数据映射和旧列删除不由 V54/V55 自动完成。
- UI 已区分普通管理员和主管理员展示入口；最终授权以服务端 `AuthorizationService` 为准。

## 授权模型

### 基础角色语义

- `USER`：个人账号能力及其已显式授权的业务读取功能；不进入 `/admin` 工作台。
- `ADMIN`：进入常规 `/admin` 工作台并执行普通管理能力；不自动获得主管理权限。
- `SUPER_ADMIN`：拥有常规管理员能力，并可管理角色与权限、执行受控的微信重构、查看全员统计及其他明确标为高危的系统管理操作。

角色代码稳定且不可由客户端提交为授权凭证。用户状态不是角色：`DISABLED` 用户即使保留角色和授权记录也必须被拒绝。

### 权限目录

| 权限代码 | 语义 |
|---|---|
| `admin.dashboard.read` | 常规管理工作台概览 |
| `admin.vehicles.read` / `admin.vehicles.write` | 管理端车辆查询与维护，仍受车辆领域规则约束 |
| `admin.imports.manage` | 导入预览及普通导入管理 |
| `admin.audit.read` | 查看管理审计记录 |
| `admin.users.read` | 查看账号列表和账号基础状态 |
| `admin.users.manage` | 创建/修改账号角色、状态及访问授权 |
| `schedule.read` | 访问排班读取 API；还必须满足启用的参与者关系 |
| `schedule.manage` | 排班配置、模板和申请管理 |
| `workorder.read` | 读取微信工单及相关目录 |
| `workorder.rebuild` | 微信重构、备份校验、清理和锁管理 |
| `vehicle.long_term.read` | 读取长期通行车辆数据 |
| `vehicle.resident_remarks.read` | 读取居民备注等受限字段 |
| `statistics.read_all` | 查询全员统计范围；普通用户仍只允许自己的范围 |
| `client_policy.manage` | 管理客户端运行策略及 API/更新端点 |

新增权限默认拒绝，必须显式加入角色权限、用户覆盖和测试。

### 用户级权限覆盖与计算

授权数据以角色、权限目录、角色权限关联和用户权限覆盖四类记录表达。每用户只绑定一个基础角色；用户覆盖以 `(user_id, permission_code)` 唯一，效应为 `ALLOW` 或 `DENY`，并记录修改者和时间。

判定顺序：停用用户一律拒绝；若存在用户 `DENY` 则拒绝；否则若存在用户 `ALLOW` 则允许；否则按基础角色权限判定；没有匹配授权一律拒绝。领域约束在权限点通过后继续执行。

主管理员界面展示“角色继承权限”和“用户覆盖权限”两层。所有权限变更由服务端校验并写审计。

### 主管理员保护

主管理员身份来自数据库受保护授权关系，不由用户名单独决定。只允许具备 `admin.users.manage` 且属于受保护管理角色的操作者调整权限。必须保证至少一个 ACTIVE 的 `SUPER_ADMIN`；阻止自我降级/停用、移除最后一个主管理员，以及普通 `ADMIN` 转让主管理员能力。相关检查在事务内锁定并验证，避免并发操作造成最后一个主管理员被移除。

每次权限覆盖变更至少记录操作者、目标用户、权限代码、旧值、新值、请求关联 ID、时间和成功/拒绝结果；敏感审计不可由普通管理员删除或篡改。

## 旧字段兼容与迁移

旧字段候选映射：`schedule_access_enabled` → `schedule.read`；`wechat_work_order_access_enabled` → `workorder.read`；`other_long_term_access_enabled` → `vehicle.long_term.read`；`resident_remarks_access_enabled` → `vehicle.resident_remarks.read`。候选映射必须按目标数据库逐用户差异报告核实，不得把 `update_policy` 放入授权迁移。

迁移按 expand → backfill → compare → switch → contract 进行：V54 只扩展授权目录和关系结构，V55 增加刷新会话 `auth_version` 绑定；生产 backfill、差异报告审批和旧列 contract migration 必须另行执行和审批。不得自动把所有 `ADMIN` 提升到 `SUPER_ADMIN`，也不得因缺少旧布尔值静默撤销可见能力。

## 权限变更即时生效

JWT 校验依据用户状态、角色和 `auth_version` 校验令牌。权限角色/覆盖变更递增用户 `auth_version`，刷新会话绑定该版本，旧刷新会话不能继续使用旧授权；授权判断应从可信服务端上下文读取。若增加权限缓存，缓存键须包含用户 ID 与授权版本，变更提交后同步失效。

兼容期的旧 API 布尔字段从有效权限计算派生，避免双写两套真值。Android/Web 消费方保持兼容测试；不改变 Android 本地缓存架构。

## 请求标识设计

### 标识职责与兼容

- `requestId`：服务端用于日志关联和内部追踪；与数据库主键、授权凭证无关。
- `traceId`：W3C Trace Context 128 位 trace ID，用于跨服务追踪；不由客户端 `X-Request-ID` 覆盖。
- `X-Request-ID`：合法客户端值按既有兼容规则接受并回传；非法或超长值忽略，内部仍生成独立 `requestId`。
- 日志、MDC、Sentry 分别记录 `requestId` 与 `traceId`；响应兼容字段不在未验证前改变 Android/Web 反序列化契约。

### PostgreSQL sequence 号段

应用通过 PostgreSQL sequence/号段接口领取 `[start, end]`，本地原子计数器从 `start` 分配到 `end`；耗尽后再领取。不同实例依靠数据库序列/原子更新确保号段不重叠；允许因进程崩溃、扩容或重启产生跳号，不回收已领取但未用完的号段。数据库不可用且本地号段耗尽时不得回退到可能重复的随机数字算法。

### W3C traceId 与观测

每请求建立 trace 上下文：优先接受语法合法的 W3C `traceparent` trace ID；否则生成新 128 位 trace ID。`RequestObservability` 输出 JSON 日志；MDC 在请求结束后清理；Sentry 使用 `plateview.request_id`、`plateview.trace_id`、`http.method`、`http.route`、`plateview.user_id` 标签，不发送请求体和 PII。

## 数据库访问与 OpenAPI 同步设计

- 持久化统一使用 jOOQ 3.19.18 参数化查询/DSL；`JooqConfiguration.dsl(dataSource|connection)` 共享事务连接。
- jOOQ codegen 只连接隔离 PostgreSQL，输出 `build/generated/jooq`，不提交生成物。
- OpenAPI 插件为 `io.github.smiley4:ktor-swagger-ui:4.1.7`，spec ID 为 `api`；暴露 `/api.json`、`/swagger`、`/health` 代表性路由。
- `openapi.enabled` 可关闭；`openapi.production=true` 关闭文档路由；`pathFilter` 排除内部微信同步、管理排班、Swagger/API 自身路径。
- 新增对外路由必须补 documented route、OpenAPI 解析/隔离测试和文档。

## 设计验收标准

1. 每条当前受保护路由映射到明确权限点；未配置权限默认拒绝。
2. 三个基础角色权限矩阵按角色授权配置生效；高危管理能力不被普通 `ADMIN` 默认为拥有。
3. 单账号 `ALLOW` 与 `DENY` 可审计、可回滚，且 `DENY` 优先；用户停用和授权变更使旧授权失效。
4. 旧数据每个用户的新旧授权结果可比较；迁移统计、未解释差异和回填结果可复核。
5. 最后一个 ACTIVE `SUPER_ADMIN` 不能被停用或降级；并发操作安全。
6. Sequence 号段并发领取无重叠；进程重启不复用已领取号段；崩溃可跳号；号段耗尽与数据库不可用有确定行为。
7. 合法客户端 `X-Request-ID` 回传测试保持通过；requestId 和 traceId 分字段写入结构化日志；MDC/协程上下文不跨请求泄漏。
8. jOOQ 生成、迁移和真实 PostgreSQL 集成测试通过；OpenAPI 生产隔离和代表性路由测试通过。

## 当前实施阶段

1. 已完成：授权目录/关系模型、`AuthorizationService`、主管理员保护、真实 PostgreSQL 集成测试和错误响应映射。
2. 已完成：旧权限字段有效权限投影、只读差异报告和兼容期门禁。
3. 已完成：jOOQ 全量迁移，服务端 JDBC 手写 SQL 调用清零。
4. 已完成：请求上下文、MDC/JSON 日志、Sentry 标签、OpenAPI/Swagger 最小接入和测试。
5. 尚未完成：生产 RBAC 数据回填、差异报告审批、客户端旧字段兼容确认、备份恢复演练审批和 contract migration 单独审批。
