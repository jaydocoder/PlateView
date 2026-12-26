package com.jaydocoder.plateview.server.auth

import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.jooq.tables.Users.USERS
import java.sql.Connection
import javax.sql.DataSource

data class AuthorizationDiff(
    val userId: Long,
    val permissionCode: PermissionCode,
    val legacyAllowed: Boolean,
    val newAllowed: Boolean,
)

object AuthorizationMigrationReport {
    private val legacyMappings = mapOf(
        "schedule_access_enabled" to PermissionCode.SCHEDULE_READ,
        "wechat_work_order_access_enabled" to PermissionCode.WORKORDER_READ,
        "other_long_term_access_enabled" to PermissionCode.VEHICLE_LONG_TERM_READ,
        "resident_remarks_access_enabled" to PermissionCode.VEHICLE_RESIDENT_REMARKS_READ,
    )

    fun compareLegacyAndNew(dataSource: DataSource): List<AuthorizationDiff> {
        val users = dataSource.connection.use { connection -> legacyUsers(connection) }
        val repository = AuthorizationRepository(dataSource)
        return users.flatMap { user ->
            val effective = repository.effectivePermissions(user.id)
            PermissionCode.entries.mapNotNull { code ->
                val legacy = user.legacyPermissions[code] ?: return@mapNotNull null
                val newAllowed = code in effective
                if (legacy != newAllowed) AuthorizationDiff(user.id, code, legacy, newAllowed) else null
            }
        }
    }

    private fun legacyUsers(connection: Connection) = JooqConfiguration.dsl(connection)
        .select(
            org.jooq.impl.DSL.field("id", Long::class.java).`as`("id"),
            org.jooq.impl.DSL.field("schedule_access_enabled", Boolean::class.java).`as`("schedule_access_enabled"),
            org.jooq.impl.DSL.field("wechat_work_order_access_enabled", Boolean::class.java).`as`("wechat_work_order_access_enabled"),
            org.jooq.impl.DSL.field("other_long_term_access_enabled", Boolean::class.java).`as`("other_long_term_access_enabled"),
            org.jooq.impl.DSL.field("resident_remarks_access_enabled", Boolean::class.java).`as`("resident_remarks_access_enabled"),
        )
        .from(USERS)
        .orderBy(org.jooq.impl.DSL.field("id"))
        .fetch()
        .map { result ->
            LegacyUser(
                id = result.get("id", Long::class.java)!!,
                legacyPermissions = buildMap<PermissionCode, Boolean> {
                    legacyMappings.forEach { (column, code) ->
                        put(code, result.get(column, Boolean::class.java) ?: false)
                    }
                },
            )
        }

    private data class LegacyUser(val id: Long, val legacyPermissions: Map<PermissionCode, Boolean>)
}
