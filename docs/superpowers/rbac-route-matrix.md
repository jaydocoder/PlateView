# PlateView RBAC 路由矩阵（Task 1 基线）

> 这是既有服务端行为盘点及目标 RBAC 基线，不代表已实现新 permission code，也不把 UI 隐藏视作授权。路由按 Ktor feature 的父子 path 展开；所有标为 authenticated 的路径由 `access-token` authenticate 包裹。新授权上线前须逐用户对比旧判定，不能据用户名或角色名猜测迁移。

## 角色判定约定

- 下表“USER/ADMIN/SUPER_ADMIN”表示目标角色默认行为；三者均受显式用户 DENY 优先和 DISABLED 一律拒绝约束。SUPER_ADMIN 默认继承 ADMIN 能力，但不跳过领域过滤。
- 当前代码尚未全量接入新授权服务：`requireAdministrator`、`isPrimaryAdministrator` 与旧字段 SQL 是实际服务端检查；下表“目标”不能误读为现状已保护完备。
- 账号基础列表 `GET /admin/users` 对所有管理员开放。现有创建/更新接口允许管理员变更 role/status；不能将其描述为普通 ADMIN 已禁止的现状。迁移必须明确保留/收窄兼容行为，不能静默改写接口契约。

## 服务端路由清单与目标矩阵

| Route / method | 当前服务端 check（源文件:行） | USER | ADMIN | SUPER_ADMIN | 领域二次条件 / 备注 |
|---|---|---|---|---|---|
| `GET /health` | 无；Application.kt:53 | 允许 | 允许 | 允许 | 健康检查 |
| `POST /auth/web-login`, `/web-refresh`, `/web-logout`, `/auth/login`, `/auth/refresh` | 路由公开；AuthFeature.kt:86-121 | 允许 | 允许 | 允许 | 登录/refresh 自行校验凭证与状态 |
| `POST /auth/logout`, `GET /auth/session`, `GET /auth/profile`, `POST /auth/profile/avatar`, `GET /auth/profile/avatar`, `POST /auth/profile/avatar/delete` | `access-token`；AuthFeature.kt:130-163 | 允许 | 允许 | 允许 | 当前用户上下文；停用/过期 auth_version 拒绝 |
| `GET /admin/session` | token + `requireAdministrator`；AuthFeature.kt:170-172 | 拒绝 | 允许 | 允许 | 用于工作台会话能力 |
| `GET /admin/dashboard-summary` | `requireAdministrator`；AdminManagementFeature.kt:35-37 | 拒绝 | 允许 | 允许 | 管理概览 |
| `GET /admin/vehicles/creation-capabilities`, `GET /admin/vehicles`, `POST /admin/vehicles`, `GET /admin/vehicles/{vehicleId}`, `PUT /admin/vehicles/{vehicleId}`, `POST /admin/vehicles/{vehicleId}/status`, `DELETE /admin/vehicles/{vehicleId}` | 每路由 `requireAdministrator`；AdminManagementFeature.kt:40-107 | 拒绝 | 允许 | 允许 | 车辆类别/状态 scope；普通管理员类别创建/变更受 AdminVehicleCreationPolicy 限制；DELETE 实为设 BLACKLISTED |
| `GET /admin/users` | `requireAdministrator`；AdminManagementFeature.kt:111-117 | 拒绝 | 允许（基础列表） | 允许 | ADMIN 响应的头像/资料管理能力受限；列表不能泄露密码或授权内部数据 |
| `POST /admin/users`, `PUT /admin/users/{userId}` | `requireAdministrator`；AdminManagementFeature.kt:119-140 | 拒绝 | **现状可调用，目标高危写授权须单独决策** | 允许 | POST 创建账号；PUT 可写 role/status/旧访问字段/update_policy；旧 UI 测试明确普通管理员保存 role/status。不得把此现状误报为 ADMIN 无写能力 |
| `POST /admin/users/{userId}/avatar`, `POST /admin/users/{userId}/avatar/delete` | 路由仅 `requireAdministrator`；AdminManagementFeature.kt:142-157；service 统一 `requirePrimaryAdministrator` 限制；AdminManagementService.kt:310-344、549-550 | 拒绝 | 拒绝（默认拒绝；不得借 ADMIN 通用入口绕过） | 需 `admin.users.manage`（目标） | 高危其他账号资料写操作；现状须核实 service 调用的 profile-change 检查及头像限制，目标不授予 ADMIN |
| `GET /admin/users/{userId}/avatar` | 路由仅 `requireAdministrator`；AdminManagementFeature.kt:159-167；服务读取 `userAvatar` | 拒绝 | 需 `admin.users.read`（目标待确认） | 需 `admin.users.read`（目标待确认） | 现有检查未见 primary 限制；目标读取范围/隐私边界待产品确认，确认前默认拒绝 |
| `GET /admin/imports`, `GET /admin/audit` | `requireAdministrator`；AdminManagementFeature.kt:171-178 | 拒绝 | 允许 | 允许 | 分页、审计记录可见范围按服务实现 |
| `POST /admin/imports/preview`, `GET /admin/imports/{batchId}`, `GET /admin/imports/{batchId}/rows/{rowId}`, `POST /admin/imports/{batchId}/rows/resolutions`, `POST /admin/imports/{batchId}/publish`, `POST /admin/imports/{batchId}/rollback` | `requireAdministrator`；ImportPreviewFeature.kt:34-109 | 拒绝 | 允许 | 允许 | 批次状态/版本与行解析业务校验 |
| `GET /schedule/week`, `GET /schedule/month` | token；ScheduleFeature.kt:45-56；SQL 检查 `schedule_access_enabled` | 需 `schedule.read` | 需 `schedule.read` | 需 `schedule.read` | USER/ADMIN 必须 ACTIVE 且 participant.enabled 与旧 schedule flag 均满足；SUPER_ADMIN 不得绕过参与者关系。管理端读取配置另列 |
| `GET /admin/schedules/configuration` | `requireAdministrator` + primary；ScheduleFeature.kt:59-62、123-129 | 拒绝 | 拒绝 | `schedule.manage` | 当前仅 username admin 的 ACTIVE ADMIN |
| `PUT /admin/schedules/configuration` | `requireAdministrator` + primary；ScheduleFeature.kt:63-68、123-129 | 拒绝 | 拒绝 | `schedule.manage` | 当前仅 username admin；版本与配置校验 |
| `GET /admin/schedules/templates`、`GET /admin/schedules/templates/{templateId}/preview` | `requireAdministrator` + primary；ScheduleFeature.kt:69-72、91-95、123-129 | 拒绝 | 拒绝 | `schedule.manage` | 当前仅 username admin |
| `POST /admin/schedules/templates`、`PUT /admin/schedules/templates/{templateId}`、`DELETE /admin/schedules/templates/{templateId}` | `requireAdministrator` + primary；ScheduleFeature.kt:73-89、123-129 | 拒绝 | 拒绝 | `schedule.manage` | 当前仅 username admin；模板验证 |
| `POST /admin/schedules/applications` | `requireAdministrator` + primary；ScheduleFeature.kt:96-102、123-129 | 拒绝 | 拒绝 | `schedule.manage`（实现前产品/权限矩阵待确认） | 对模板应用触发排班写入，未有独立角色证据；确认前默认拒绝 |
| `GET /work-orders/home-search`, `/search`, `/messages/search`, `/messages/{messageId}`, `/messages/catalog/changes`, `/messages/catalog/full`, `/messages/{messageId}/attachments/{attachmentId}`, `/catalog/version`, `/catalog/changes`, `/catalog/full`, `/attachments`, `/attachments/manifest`, `/attachments/{attachmentId}`, `/{recordId}`, `/{recordId}/history`, `/{recordId}/images/{imageId}`（均 GET；base `/work-orders`） | `access-token`；WorkOrderFeature.kt:90-269；WorkOrderService 对 ACTIVE + `(admin 特例 OR wechat_work_order_access_enabled)` 检查 | 需 `workorder.read` | 需 `workorder.read` | 需 `workorder.read` | 附件/记录可见性、同步完整性与旧字段；不把 read 等同 rebuild |
| `POST /work-orders/attachments/cache-status` | token；WorkOrderFeature.kt:215-220 | 需 `workorder.read` | 需 `workorder.read` | 需 `workorder.read` | 客户端缓存状态上报，按关联记录校验 |
| `PUT /work-orders/records/{recordId}` | primary；WorkOrderFeature.kt:385-390、454-457 | 拒绝 | 拒绝（`workorder.manage` 目标授权待确认） | `workorder.manage` 待确认 | 记录修正不是重构；权限 code/ADMIN 是否可用证据不足，确认前默认拒绝 |
| `PUT /work-orders/images/{imageId}/association`, `DELETE /work-orders/images/{imageId}/association` | primary；WorkOrderFeature.kt:392-404、454-457 | 拒绝 | 拒绝（`workorder.manage` 目标授权待确认） | `workorder.manage` 待确认 | 图片关联维护；不得映射为 `workorder.rebuild`，权限 code/角色待确认，确认前默认拒绝 |
| `POST /work-orders/images/{imageId}/ignore` | primary；WorkOrderFeature.kt:406-411、454-457 | 拒绝 | 拒绝（`workorder.manage` 目标授权待确认） | `workorder.manage` 待确认 | 记录/图片管理而非 rebuild；权限 code/角色待确认，确认前默认拒绝 |
| `GET /work-orders/images/{imageId}`, `GET /work-orders/passage-senders` | primary；WorkOrderFeature.kt:413-425、454-457 | 拒绝 | 拒绝 | `workorder.read` 待确认 | 管理端视图现状 primary；目标读权限范围需确认，默认拒绝 |
| `PUT /work-orders/passage-senders/{senderUsername}` | primary；WorkOrderFeature.kt:427-433、454-457 | 拒绝 | 拒绝（`workorder.manage` 目标授权待确认） | `workorder.manage` 待确认 | 发送者规则配置非 rebuild；权限 code/角色待确认，确认前默认拒绝 |
| `GET /internal/wechat/rebuild-status`, `POST /internal/wechat/messages/batch`, `/sync/reconcile`, `/heartbeat`, `/images`, `/attachments` | 当前为内部路由；WorkOrderFeature.kt:49-88 | 拒绝（非客户端） | 拒绝（非客户端） | 拒绝（非客户端） | 内部集成凭据/网络边界，不当作用户角色授权入口 |
| `GET /admin/wechat-sync/backups`、`POST /admin/wechat-sync/backups/{backupId}/restore` | primary；WorkOrderFeature.kt:273-282、454-457 | 拒绝 | 拒绝 | `workorder.rebuild` | restore 属高危备份恢复；业务校验及审计 |
| `POST /admin/wechat-sync/rebuild/preview`、`POST /admin/wechat-sync/rebuild/{runId}/lock`、`POST /admin/wechat-sync/rebuild/{runId}/backup-verify`、`POST /admin/wechat-sync/rebuild/{runId}/clean`、`POST /admin/wechat-sync/rebuild/{runId}/cleanup-files`、`POST /admin/wechat-sync/rebuild/{runId}/verify`、`POST /admin/wechat-sync/rebuild/{runId}/unlock` | primary；WorkOrderFeature.kt:284-343、454-457 | 拒绝 | 拒绝 | `workorder.rebuild` | rebuild 生命周期、锁、备份校验与清理；业务确认及审计 |
| `GET /admin/wechat-sync/rebuild/current` | primary；WorkOrderFeature.kt:345-349、454-457 | 拒绝 | 拒绝 | `workorder.rebuild` | 查询当前重构批次，由 `rebuildService.current()` 提供；没有当前批次时返回 204 |
| `GET /admin/wechat-sync/status`、`GET /admin/wechat-sync/cache-status`、`GET /admin/wechat-sync/issues`、`GET /admin/wechat-sync/records/search` | primary；WorkOrderFeature.kt:350-353、354-366、367-379、380-384、454-457 | 拒绝 | 待确认，默认拒绝 | 待确认，默认拒绝 | 独立诊断读取：同步来源状态、附件缓存汇总、同步问题与完整性、工单记录搜索；均由工单服务查询，不属于重构生命周期。目标权限 code 待确认，默认拒绝；不得复用 `workorder.rebuild` |
| `/admin/wechat-sync` 下 `PUT /records/{recordId}`, `PUT/DELETE /images/{imageId}/association`, `POST /images/{imageId}/ignore`, `GET /images/{imageId}`, `GET /passage-senders`, `PUT /passage-senders/{senderUsername}` | primary；WorkOrderFeature.kt:385-435、454-457 | 拒绝 | 拒绝 | 拒绝（实现前产品/权限矩阵待确认） | 与用户端 `/work-orders` 同类操作逐 method 处理；前缀不能成为 rebuild 权限依据；route group 的管理端行为与权限 code 不足以定论，确认前默认拒绝；不能凭路径提升 SUPER_ADMIN |
| `GET /vehicles/search`, `GET /vehicles/catalog/version`, `/vehicles/catalog`, `/vehicles/catalog/full`, `/vehicles/catalog/changes`, `GET /vehicles/{vehicleId}` | token；VehicleQueryFeature.kt:30-106；VehicleQueryService.kt:18-31 | 需对应车辆读权限 | 需对应车辆读权限 | 允许（DENY 优先） | long-term 与 resident remarks 分开控制；类别/状态范围及字段脱敏继续执行 |
| `GET /statistics`（默认 `scope=ME`） | token；VehicleStatisticsFeature.kt:32-45；scope 判定 244-252 | 允许本人范围 | 允许本人范围 | 允许（DENY 优先） | `scope=ALL` 另需 `statistics.read_all` |
| `GET /statistics/events`（默认 `scope=ME`） | token；VehicleStatisticsFeature.kt:46-64；scope 判定 244-252 | 允许本人范围 | 允许本人范围 | 允许（DENY 优先） | `scope=ALL` 同样需 `statistics.read_all`，不是只保护 GET `/statistics` |
| `POST /statistics/events` | token；VehicleStatisticsFeature.kt:65-70 | 允许本人范围 | 允许本人范围 | 允许 | event 写入与 actor/user 绑定、参数/幂等校验；不接受 ALL 读取权限替代 |
| `GET /statistics?scope=ALL`、`GET /statistics/events?scope=ALL` | 当前 primary；VehicleStatisticsFeature.kt:36-43、50-63、244-248 | 拒绝 | 拒绝 | 需 `statistics.read_all`（DENY 优先） | 两个 GET 均由同一 scope 校验；不得遗漏 events endpoint |
| `GET /client/runtime-policy`, `GET /client/catalog-state`, `POST /client/cache-reset/ack` | token；ClientPolicyFeature.kt:36-49 | 按现有登录契约 | 按现有登录契约 | 按现有登录契约 | 用户状态、缓存版本/ack 参数；非管理员 policy 管理 |
| `PUT /admin/client-policy/limits`, `/api-endpoint`, `/update-endpoint`; `POST /admin/client-policy/api-endpoint/test`, `/update-endpoint/test` | token + `isPrimaryAdministrator`；ClientPolicyFeature.kt:51-80、97、129 | 拒绝 | 拒绝 | 需 `client_policy.manage` | 值校验；endpoint test 仍属敏感管理操作 |
| `POST /admin/users/{userId}/cache-reset` | token + primary-admin service check；ClientPolicyFeature.kt:83-105 | 拒绝 | 拒绝 | 需专属管理权限（建议 `admin.users.manage`） | 目标用户存在、缓存重置；不是公开 client ack |

## 账号边界与现有行为差异

- 普通 ADMIN 的基础账号列表 GET 由 `AdminManagementFeature.kt:111-117` 的 `requireAdministrator` 保护，确实可读取。现有 API 还允许 ADMIN POST/PUT 用户及 role/status（同文件 119-140）；`AdminManagementService.kt:249-282` 检查自我变更/最后 ACTIVE ADMIN，但不是“ADMIN 不能写角色”的现状。设计目标禁止 ADMIN 管理角色/覆盖，属于迁移边界，不可无兼容决策直接宣称已成立。
- 用户名 `admin` 的 primary 特例由 `auth/PrimaryAdministrator.kt:5-7` 查询 username+role+ACTIVE；调用点包括排班、统计、client policy、工单重构、用户资料/字段。它是现有实现，不是可用于未知账号自动授权迁移的证据。
- 账号更新还包含四个旧字段的写入/投影；上线需保留兼容期并比对每用户新旧结果。`update_policy` 仅业务策略，不是 RBAC 权限。

## 四个旧字段候选映射（非迁移结论）

| 旧字段 | 候选 permission | 必须保留/核实 |
|---|---|---|
| `schedule_access_enabled` | `schedule.read` | 还要求 ACTIVE 与 `schedule_participants.enabled`; primary 管理员当前有特例，不能直接扩成角色语义 |
| `wechat_work_order_access_enabled` | `workorder.read` | 当前 `admin` 特例仅体现读取/兼容投影；`workorder.rebuild` 是独立高危能力 |
| `other_long_term_access_enabled` | `vehicle.long_term.read` | 车辆查询按类别/状态和字段 scope 过滤 |
| `resident_remarks_access_enabled` | `vehicle.resident_remarks.read` | 不得由长期车辆权限推导备注字段权限 |

仅为候选逐项映射。必须对目标库 ACTIVE/非 ACTIVE 全用户生成旧/新判定差异；既不能仅凭 role=ADMIN 或 username=admin 推断 SUPER_ADMIN，也不能把未知账号的授权静默扩大或撤销。`update_policy` 不迁移。

## UI 权限测试所覆盖的契约

- `web/playwright/account-permissions.pw.ts`: 普通管理员角色/状态保存及 primary-admin 账号只读 UI；证明既有写行为需兼容审阅，不证明 API RBAC 已收紧。
- `web/playwright/dock-permissions.pw.ts`: dock/sidebar 按角色及 schedule/primary 标志展示导航；仅 UI 可见性。
- `web/playwright/rebuild-permissions.pw.ts`: primary admin 可见 rebuild、普通 ADMIN 不见、非管理员不显示工作台；仅 UI，不验证服务端越权拒绝。

## 基线验收

- USER 对任何 `/admin/**` 服务端拒绝；ADMIN 可读普通工作台与账号基础 GET；管理 role/override、微信 rebuild、全员统计及 client policy 不应属于普通 ADMIN 的新目标权限。
- SUPER_ADMIN 继承 ADMIN，并以专属权限点获取高危能力；用户 DENY 始终优先，不能移除最后一个 ACTIVE SUPER_ADMIN。
- `schedule.read` 不绕过启用参与者关系；车辆 scope/字段脱敏不因角色升级而消失。
- 服务端必须逐路由保留独立授权点和领域校验；未配置/未知 permission 默认拒绝。
