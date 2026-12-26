# PlateView RBAC 路由矩阵（当前实现）

> 本矩阵以当前服务端实现和 `AuthorizationService` 权限点为准。角色为 `USER`、`ADMIN`、`SUPER_ADMIN`；所有角色仍受用户级 `ALLOW`/`DENY`、`DENY` 优先和 `DISABLED` 拒绝约束。服务端路由鉴权与领域二次校验缺一不可，UI 隐藏入口不视为授权。

## 角色判定约定

- `USER`：默认无管理权限；可访问本人认证、个人资料、查询和已显式授予的业务读权限。
- `ADMIN`：常规管理角色，默认能力来自 `role_permissions` 的实际配置；高危能力不作为普通管理员默认能力。
- `SUPER_ADMIN`：继承常规管理员能力，并通过专属权限或显式角色授权获得高危能力。
- `DISABLED`：一律拒绝。
- 未知权限、未配置授权、缺失权限点：默认拒绝。
- 排班参与者、车辆类别/状态、字段脱敏、微信对象可见性等业务约束在权限点通过后继续执行。
- 旧 `users.role` 和用户名 `admin` 仅保留兼容/初始化边界，不能作为最终授权依据。

## 服务端路由矩阵

| Route / method | 服务端权限检查 | USER | ADMIN | SUPER_ADMIN | 领域条件 / 备注 |
|---|---|---|---|---|---|
| `GET /health` | 无 | 允许 | 允许 | 允许 | 健康检查；生产关闭文档路由不影响此接口 |
| `POST /auth/web-login`, `/web-refresh`, `/web-logout`, `/auth/login`, `/auth/refresh` | 路由公开；凭证和 `auth_version` 校验 | 允许 | 允许 | 允许 | 登录/refresh 自行校验凭证与状态 |
| `POST /auth/logout`, `GET /auth/session`, `GET /auth/profile`, `POST /auth/profile/avatar`, `GET /auth/profile/avatar`, `POST /auth/profile/avatar/delete` | `access-token` | 本人允许 | 本人允许 | 本人允许 | 停用、过期或 `auth_version` 变化拒绝 |
| `GET /api.json`, `GET /swagger` | 无 | 开发/本地允许 | 开发/本地允许 | 开发/本地允许 | `openapi.enabled=false` 关闭；`openapi.production=true` 隐藏 |
| `GET /admin/dashboard-summary` | `admin.dashboard.read` | 拒绝 | 按授权 | 按授权 | 管理概览 |
| `GET /admin/vehicles/creation-capabilities`, `GET /admin/vehicles` | `admin.vehicles.read`；创建能力接口为 `admin.vehicles.write` | 拒绝 | 按授权 | 按授权 | 车辆类别/状态过滤；创建能力由服务端策略计算 |
| `POST /admin/vehicles`, `PUT /admin/vehicles/{vehicleId}`, `POST /admin/vehicles/{vehicleId}/status`, `DELETE /admin/vehicles/{vehicleId}` | `admin.vehicles.write` | 拒绝 | 按授权 | 按授权 | 普通管理员仅可新增 `OTHER_LONG_TERM`，不得改类；DELETE 为逻辑 `BLACKLISTED` |
| `GET /admin/users` | `admin.users.read` | 拒绝 | 按授权 | 按授权 | 响应不泄露密码或授权内部数据 |
| `POST /admin/users`, `PUT /admin/users/{userId}` | `admin.users.manage` | 拒绝 | 仅显式授权 | 按授权 | 角色/状态保护、最后有效管理员保护；旧字段兼容写路径需遵守兼容策略 |
| `POST /admin/users/{userId}/avatar`, `POST /admin/users/{userId}/avatar/delete` | `admin.users.manage` | 拒绝 | 仅显式授权 | 按授权 | 其他账号资料写操作受受保护管理条件限制 |
| `GET /admin/users/{userId}/avatar` | `admin.users.read` | 拒绝 | 按授权 | 按授权 | 头像读取；按用户授权与领域规则 |
| `GET /admin/imports`, `GET /admin/audit` | `admin.imports.manage` / `admin.audit.read` | 拒绝 | 按授权 | 按授权 | 分页、审计可见范围按服务实现 |
| `POST /admin/imports/preview`, `GET /admin/imports/{batchId}`, `GET /admin/imports/{batchId}/rows/{rowId}`, `POST /admin/imports/{batchId}/rows/resolutions`, `POST /admin/imports/{batchId}/publish`, `POST /admin/imports/{batchId}/rollback` | `admin.imports.manage` | 拒绝 | 按授权 | 按授权 | 批次状态、版本、待确认行和解析业务校验 |
| `GET /schedule/week`, `GET /schedule/month` | `schedule.read` 或 `schedule.manage` | 按授权且为启用参与者 | 按授权且为启用参与者 | 按授权且为启用参与者 | 停用账号/参与者禁用拒绝；管理者查看规则按服务实现 |
| `GET /admin/schedules/configuration`、`PUT /admin/schedules/configuration`、模板配置/创建/更新/删除/预览、`POST /admin/schedules/applications` | `schedule.manage` | 拒绝 | 按授权 | 按授权 | 模板版本、生效日期、循环天数和参与者校验 |
| `GET /work-orders/home-search`, `/search`, `/messages/search`, `/messages/{messageId}`, `/messages/catalog/changes`, `/messages/catalog/full`, `/messages/{messageId}/attachments/{attachmentId}`, `/catalog/version`, `/catalog/changes`, `/catalog/full`, `/attachments`, `/attachments/manifest`, `/attachments/{attachmentId}`, `/{recordId}`, `/{recordId}/history`, `/{recordId}/images/{imageId}` | `workorder.read` | 按授权 | 按授权 | 按授权 | 业务对象可见性、附件可用性、目录版本和领域过滤 |
| `POST /work-orders/attachments/cache-status` | `workorder.read` | 按授权 | 按授权 | 按授权 | 按当前用户与客户端实例上报，禁止伪造其他账号 |
| `PUT /work-orders/records/{recordId}`, `PUT/DELETE /work-orders/images/{imageId}/association`, `POST /work-orders/images/{imageId}/ignore`, `GET /work-orders/images/{imageId}`, `GET /work-orders/passage-senders`, `PUT /work-orders/passage-senders/{senderUsername}` | 管理端维护由 `workorder.rebuild` 或服务端受保护管理权限控制 | 拒绝 | 仅显式授权 | 按授权 | 记录修正/附件关联/发送者规则属于维护操作，不映射为普通读取 |
| `GET /vehicles/search`, `GET /vehicles/catalog/version`, `/vehicles/catalog`, `/vehicles/catalog/full`, `/vehicles/catalog/changes`, `GET /vehicles/{vehicleId}` | 认证 + 有效车辆权限/策略 | 按有效权限 | 按有效权限 | 按有效权限 | 长期车辆、居民备注、类别/状态和字段脱敏分别控制 |
| `GET /statistics`、`GET /statistics/events`（默认 `scope=ME`） | 认证 + 本人范围 | 本人范围 | 本人范围 | 本人范围 | `scope=ALL` 需要 `statistics.read_all` |
| `GET /statistics`、`GET /statistics/events`（`scope=ALL`） | `statistics.read_all` | 拒绝 | 仅显式授权 | 按授权 | 两个 GET 都必须检查 |
| `POST /statistics/events` | 认证 + 本人事件绑定 | 允许本人事件 | 允许本人事件 | 允许本人事件 | 不接受 `scope=ALL` 替代写入权限 |
| `GET /client/runtime-policy`, `GET /client/catalog-state`, `POST /client/cache-reset/ack` | 认证 | 允许本人 | 允许本人 | 允许本人 | 返回/确认当前用户策略、目录版本与缓存实例状态 |
| `/admin/client-policy`、`/admin/client-policy/limits`、`/api-endpoint`、`/update-endpoint`、端点测试 | `client_policy.manage` | 拒绝 | 仅显式授权 | 按授权 | 值校验、端点测试和审计 |
| `POST /admin/users/{userId}/cache-reset` | `client_policy.manage` 或受保护管理权限（按当前实现） | 拒绝 | 仅显式授权 | 按授权 | 目标存在、缓存重置；不是公开 client ack |
| `GET /internal/wechat/rebuild-status`, `POST /internal/wechat/messages/batch`, `/sync/reconcile`, `/heartbeat`, `/images`, `/attachments` | 内部集成边界 | 拒绝 | 拒绝 | 拒绝 | 不作为普通用户角色授权入口；使用采集器凭据/网络边界 |
| `GET /admin/wechat-sync/backups`, `POST /admin/wechat-sync/backups/{backupId}/restore` | `workorder.rebuild` | 拒绝 | 仅显式授权 | 按授权 | restore 属高危备份恢复 |
| `POST /admin/wechat-sync/rebuild/preview`、`lock`、`backup-verify`、`clean`、`cleanup-files`、`verify`、`unlock` | `workorder.rebuild` | 拒绝 | 仅显式授权 | 按授权 | rebuild 生命周期、锁、备份校验和清理；不能绕过批次确认 |
| `GET /admin/wechat-sync/rebuild/current` | `workorder.rebuild` | 拒绝 | 仅显式授权 | 按授权 | 返回当前重建批次，无批次按服务约定响应 |
| `GET /admin/wechat-sync/status`、`cache-status`、`issues`、`records/search` | 受保护管理/诊断权限（当前服务端实现） | 拒绝 | 仅显式授权 | 按授权 | 独立诊断读取，不复用普通读取替代高危权限 |
| `/admin/wechat-sync` 下记录/图片/发送者维护接口 | `workorder.rebuild` 或对应服务端管理权限 | 拒绝 | 仅显式授权 | 按授权 | 逐 method 检查，不凭路由前缀提升权限 |

## 账号与兼容边界

- `AuthorizationService` 统一计算角色授予、用户 `ALLOW`/`DENY` 和 `DISABLED`；`DENY` 优先。
- `AuthorizationRepository` 使用 advisory transaction lock 保护角色/权限覆盖变更；最后一个有效 `SUPER_ADMIN` 不能被移除。
- V54 只建立授权 schema 和目录种子，生产 `role_permissions`、`user_roles`、`user_permission_overrides` 保持为空，不回填生产数据。
- 旧列 `schedule_access_enabled`、`wechat_work_order_access_enabled`、`other_long_term_access_enabled`、`resident_remarks_access_enabled` 在兼容期保留，并仅作为兼容投影/迁移报告来源。
- 旧 `username='admin'` 仅保留在初始化账号、领域兼容校验和迁移边界；不能作为新增授权主判断。
- 生产切换前必须生成逐用户新旧判定差异，并完成客户端兼容、备份恢复演练和单独审批。

## UI 权限测试覆盖

- `web/playwright/account-permissions.pw.ts`：账号角色/状态与主管理员入口权限场景。
- `web/playwright/dock-permissions.pw.ts`：dock/sidebar 权限展示。
- `web/playwright/rebuild-permissions.pw.ts`：微信重建入口权限展示。
- 这些测试证明界面可见性和操作反馈；服务端拒绝边界由 Kotlin/PostgreSQL 集成测试和 AuthorizationService 测试证明。
