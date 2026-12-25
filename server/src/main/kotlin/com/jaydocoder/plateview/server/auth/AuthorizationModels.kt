package com.jaydocoder.plateview.server.auth

enum class PermissionCode(val value: String) {
    ADMIN_DASHBOARD_READ("admin.dashboard.read"), ADMIN_VEHICLES_READ("admin.vehicles.read"), ADMIN_VEHICLES_WRITE("admin.vehicles.write"),
    ADMIN_IMPORTS_MANAGE("admin.imports.manage"), ADMIN_AUDIT_READ("admin.audit.read"), ADMIN_USERS_READ("admin.users.read"), ADMIN_USERS_MANAGE("admin.users.manage"),
    SCHEDULE_READ("schedule.read"), SCHEDULE_MANAGE("schedule.manage"), WORKORDER_READ("workorder.read"), WORKORDER_REBUILD("workorder.rebuild"),
    VEHICLE_LONG_TERM_READ("vehicle.long_term.read"), VEHICLE_RESIDENT_REMARKS_READ("vehicle.resident_remarks.read"), STATISTICS_READ_ALL("statistics.read_all"), CLIENT_POLICY_MANAGE("client_policy.manage");

    companion object { fun fromCode(value: String): PermissionCode? = entries.firstOrNull { it.value == value } }
}

enum class PermissionEffect { ALLOW, DENY }
enum class GrantSource { ROLE, USER_ALLOW, USER_DENY, DISABLED, NO_GRANT }
data class PermissionDecision(val userId: Long, val code: PermissionCode, val allowed: Boolean, val source: GrantSource)
class AuthorizationDeniedException(val userId: Long, val code: PermissionCode) : RuntimeException("没有权限：${code.value}")
class LastActiveSuperAdminException : RuntimeException("不能移除最后一个有效的主管理员")
class UnknownPermissionException(code: String) : RuntimeException("未知权限代码：$code")
