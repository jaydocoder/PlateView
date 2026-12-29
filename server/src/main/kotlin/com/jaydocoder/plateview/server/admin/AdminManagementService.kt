package com.jaydocoder.plateview.server.admin

import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.AdminPrincipalMutationGuard
import com.jaydocoder.plateview.server.auth.AuthorizationRepository
import com.jaydocoder.plateview.server.auth.PermissionEffect
import com.jaydocoder.plateview.server.auth.AvatarUpload
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.jooq.tables.AuditLogs.AUDIT_LOGS
import com.jaydocoder.plateview.server.jooq.tables.ImportBatches.IMPORT_BATCHES
import com.jaydocoder.plateview.server.jooq.tables.LongTermProfiles.LONG_TERM_PROFILES
import com.jaydocoder.plateview.server.jooq.tables.RefreshSessions.REFRESH_SESSIONS
import com.jaydocoder.plateview.server.jooq.tables.ResidentProfiles.RESIDENT_PROFILES
import com.jaydocoder.plateview.server.jooq.tables.Users.USERS
import com.jaydocoder.plateview.server.jooq.tables.Vehicles.VEHICLES
import com.jaydocoder.plateview.server.vehicle.VehicleAccessScope
import com.jaydocoder.plateview.server.vehicle.VehicleCategory
import com.jaydocoder.plateview.server.vehicle.canViewVehicleCandidate
import com.jaydocoder.plateview.server.vehicle.canViewVehicleDetail
import com.jaydocoder.plateview.server.vehicle.normalizePlate
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import javax.sql.DataSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.jooq.impl.DSL
import org.mindrot.jbcrypt.BCrypt

internal class AdminManagementService(
    private val dataSource: DataSource,
) {
    private val authorization = AuthorizationService(dataSource)
    private val authorizationRepository = AuthorizationRepository(dataSource)
    fun isPrimaryAdministrator(actorId: Long): Boolean = authorization.hasPermission(actorId, PermissionCode.ADMIN_USERS_MANAGE)
    fun dashboardSummary(actorId: Long): AdminDashboardSummary = dataSource.connection.use { connection ->
        val canReadUsers = authorization.hasPermission(actorId, PermissionCode.ADMIN_USERS_READ)
        val canReadAudit = authorization.hasPermission(actorId, PermissionCode.ADMIN_AUDIT_READ)
        val primaryAdministrator = authorization.hasPermission(actorId, PermissionCode.ADMIN_USERS_MANAGE)
        val accessScope = connection.vehicleAccessScope(actorId)
        val dsl = JooqConfiguration.dsl(connection)
        val vehicleCount = dsl.selectCount().from(VEHICLES)
            .where(
                if (accessScope.otherLongTermAccessEnabled) DSL.noCondition()
                else DSL.field("category", String::class.java).ne("OTHER_LONG_TERM")
                    .or(DSL.field("status", String::class.java).`in`("BLACKLISTED", "STRICT_CHECK")),
            )
            .fetchOne(0, Int::class.java) ?: 0
        val userCount = if (canReadUsers) dsl.selectCount().from(USERS).fetchOne(0, Int::class.java) ?: 0 else 0
        val importBatchCount = dsl.selectCount().from(IMPORT_BATCHES).fetchOne(0, Int::class.java) ?: 0
        AdminDashboardSummary(
            vehicleCount = vehicleCount,
            userCount = userCount,
            importBatchCount = importBatchCount,
            isPrimaryAdministrator = primaryAdministrator,
            showSchedulePlanner = primaryAdministrator &&
                authorization.decision(actorId, PermissionCode.SCHEDULE_READ).source != com.jaydocoder.plateview.server.auth.GrantSource.USER_DENY &&
                authorization.hasPermission(actorId, PermissionCode.SCHEDULE_MANAGE),
            showWechatSync = primaryAdministrator && authorization.hasPermission(actorId, PermissionCode.WORKORDER_READ) &&
                authorization.hasPermission(actorId, PermissionCode.WORKORDER_REBUILD),
            canReadUsers = canReadUsers,
            canReadAudit = canReadAudit,
            updatedAt = Instant.now(),
        )
    }

    fun listVehicles(actorId: Long, keyword: String?, status: AdminVehicleStatus?, limit: Int, offset: Int): AdminVehiclePage {
        val normalizedKeyword = keyword?.takeIf(String::isNotBlank)?.let(::normalizePlate)
        return dataSource.connection.use { connection ->
            val accessScope = connection.vehicleAccessScope(actorId)
            val dsl = JooqConfiguration.dsl(connection)
            val where = DSL.noCondition()
                .let { condition ->
                    val withKeyword = if (normalizedKeyword == null) condition else condition.and(
                        DSL.field("normalized_plate").like("%$normalizedKeyword%"),
                    )
                    val withStatus = if (status == null) withKeyword else withKeyword.and(DSL.field("status").eq(status.name))
                    if (accessScope.otherLongTermAccessEnabled) withStatus else withStatus.and(
                        DSL.field("category").ne("OTHER_LONG_TERM").or(DSL.field("status").`in`("BLACKLISTED", "STRICT_CHECK")),
                    )
                }
            val items = dsl.select(
                    DSL.field("id", Long::class.java),
                    DSL.field("plate_number", String::class.java),
                    DSL.field("category", String::class.java),
                    DSL.field("status", String::class.java),
                    DSL.field("version", Int::class.java),
                    DSL.field("vehicle_type", String::class.java),
                )
                .from(VEHICLES)
                .where(where)
                .orderBy(DSL.field("status"), DSL.field("normalized_plate"), DSL.field("id"))
                .limit(limit.coerceIn(1, MAX_PAGE_SIZE))
                .offset(offset.coerceAtLeast(0))
                .fetch()
                .mapNotNull { record ->
                    val item = AdminVehicleListItem(
                        id = record.get(0, Long::class.java) ?: return@mapNotNull null,
                        plateNumber = record.get(1, String::class.java) ?: return@mapNotNull null,
                        category = VehicleCategory.valueOf(record.get(2, String::class.java) ?: return@mapNotNull null),
                        status = AdminVehicleStatus.valueOf(record.get(3, String::class.java) ?: return@mapNotNull null),
                        version = record.get(4, Int::class.java) ?: 0,
                        vehicleType = record.get(5, String::class.java),
                    )
                    item.takeIf { canViewVehicleCandidate(it.category, it.status.name, accessScope) }
                }
            val total = dsl.selectCount().from(VEHICLES).where(where).fetchOne(0, Int::class.java) ?: 0
            AdminVehiclePage(items = items, total = total)
        }
    }

    fun getVehicle(vehicleId: Long, actorId: Long): AdminVehicleRecord = dataSource.connection.use { connection ->
        val accessScope = connection.vehicleAccessScope(actorId)
        val condition = DSL.field("v.id", Long::class.java).eq(vehicleId.requirePositive("车辆标识"))
            .and(
                if (accessScope.otherLongTermAccessEnabled) DSL.noCondition()
                else DSL.field("v.category", String::class.java).ne("OTHER_LONG_TERM")
                    .or(DSL.field("v.status", String::class.java).`in`("BLACKLISTED", "STRICT_CHECK")),
            )
        val row = connection.vehicleRecordQuery(condition)
            .fetchOne() ?: throw AdminResourceNotFoundException("车辆不存在")
        row.toVehicleRecord().visibleTo(accessScope)
    }


    private fun Connection.vehicleRecordQuery(condition: org.jooq.Condition): org.jooq.SelectConditionStep<org.jooq.Record> {
        @Suppress("UNCHECKED_CAST")
        return vehicleRecordSelect(condition) as org.jooq.SelectConditionStep<org.jooq.Record>
    }

    private fun Connection.vehicleRecordSelect(condition: org.jooq.Condition): org.jooq.SelectConditionStep<org.jooq.Record18<Long, String, String, String, String, Int, String, String, Long, String, String, String, String, Long, String, String, String, String>> =
        JooqConfiguration.dsl(this)
        .select(
            DSL.field("v.id", Long::class.java).`as`("id"),
            DSL.field("v.plate_number", String::class.java).`as`("plate_number"),
            DSL.field("v.normalized_plate", String::class.java).`as`("normalized_plate"),
            DSL.field("v.category", String::class.java).`as`("category"),
            DSL.field("v.status", String::class.java).`as`("status"),
            DSL.field("v.version", Int::class.java).`as`("version"),
            DSL.field("v.vehicle_type", String::class.java).`as`("vehicle_type"),
            DSL.field("v.attributes::text", String::class.java).`as`("attributes"),
            DSL.field("rp.id", Long::class.java).`as`("resident_profile_id"),
            DSL.field("rp.owner_name", String::class.java).`as`("owner_name"),
            DSL.field("rp.identity_card_number", String::class.java).`as`("identity_card_number"),
            DSL.field("rp.contact_phone", String::class.java).`as`("contact_phone"),
            DSL.field("rp.remarks", String::class.java).`as`("resident_remarks"),
            DSL.field("lp.id", Long::class.java).`as`("long_term_profile_id"),
            DSL.field("lp.organization_name", String::class.java).`as`("organization_name"),
            DSL.field("lp.pass_holder", String::class.java).`as`("pass_holder"),
            DSL.field("lp.passage_details", String::class.java).`as`("passage_details"),
            DSL.field("lp.remarks", String::class.java).`as`("long_term_remarks"),
        )
        .from(VEHICLES.`as`("v"))
        .leftJoin(RESIDENT_PROFILES.`as`("rp")).on(DSL.field("rp.vehicle_id", Long::class.java).eq(DSL.field("v.id", Long::class.java)))
        .leftJoin(LONG_TERM_PROFILES.`as`("lp")).on(DSL.field("lp.vehicle_id", Long::class.java).eq(DSL.field("v.id", Long::class.java)))
        .where(condition)

    fun vehicleCreationCapabilities(actorId: Long): AdminVehicleCreationCapabilities = dataSource.connection.use { connection ->
        AdminVehicleCreationPolicy.capabilities(isPrimaryAdministrator(actorId))
    }

    fun createVehicle(command: AdminVehicleCommand, actorId: Long): AdminVehicleRecord {
        command.validate()
        val vehicleId = try {
            inTransaction { connection ->
                connection.requireVehicleWriteAccess(actorId, command.category)
                AdminVehicleCreationPolicy.requireCreationAllowed(
                    isPrimaryAdministrator = isPrimaryAdministrator(actorId),
                    category = command.category,
                )
                val vehicleId = JooqConfiguration.dsl(connection).insertInto(VEHICLES)
                    .columns(
                        DSL.field("plate_number"), DSL.field("normalized_plate"), DSL.field("category"),
                        DSL.field("vehicle_type"), DSL.field("status"), DSL.field("attributes"),
                        DSL.field("created_by"), DSL.field("updated_by"),
                    )
                    .values(
                        command.plateNumber.trim(), normalizePlate(command.plateNumber), command.category.name,
                        command.vehicleType.trimToNull(), AdminVehicleStatus.ACTIVE.name,
                        org.jooq.JSONB.valueOf(command.attributes.toString()), actorId, actorId,
                    )
                    .returningResult(VEHICLES.ID)
                    .fetchOne(VEHICLES.ID)
                    ?: error("创建车辆后未返回标识")
                upsertProfiles(connection, vehicleId, command, actorId)
                vehicleId
            }
        } catch (exception: SQLException) {
            throw exception.toAdminException()
        }
        return getVehicle(vehicleId, actorId)
    }

    fun updateVehicle(vehicleId: Long, command: AdminVehicleCommand, expectedVersion: Int, actorId: Long): AdminVehicleRecord {
        vehicleId.requirePositive("车辆标识")
        expectedVersion.requireNonNegative("车辆版本")
        command.validate()
        try {
            inTransaction { connection ->
                val existingCategory = connection.findVehicleCategoryForUpdate(vehicleId)
                    ?: throw AdminResourceNotFoundException("车辆不存在")
                connection.requireVehicleWriteAccess(actorId, existingCategory, command.category)
                AdminVehicleCreationPolicy.requireUpdateAllowed(
                    isPrimaryAdministrator = isPrimaryAdministrator(actorId),
                    originalCategory = existingCategory,
                    requestedCategory = command.category,
                )
                val changed = JooqConfiguration.dsl(connection).update(VEHICLES)
                    .set(DSL.field("plate_number"), command.plateNumber.trim())
                    .set(DSL.field("normalized_plate"), normalizePlate(command.plateNumber))
                    .set(DSL.field("category"), command.category.name)
                    .set(DSL.field("vehicle_type"), command.vehicleType.trimToNull())
                    .set(VEHICLES.ATTRIBUTES, org.jooq.JSONB.valueOf(command.attributes.toString()))
                    .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).add(1))
                    .set(DSL.field("updated_by"), actorId)
                    .where(DSL.field("id").eq(vehicleId))
                    .and(DSL.field("version").eq(expectedVersion))
                    .execute()
                if (changed == 0) throw vehicleWriteFailure(connection, vehicleId)
                upsertProfiles(connection, vehicleId, command, actorId)
            }
        } catch (exception: SQLException) {
            throw exception.toAdminException()
        }
        return getVehicle(vehicleId, actorId)
    }

    fun updateVehicleStatus(
        vehicleId: Long,
        status: AdminVehicleStatus,
        expectedVersion: Int,
        actorId: Long,
    ): AdminVehicleRecord {
        vehicleId.requirePositive("车辆标识")
        expectedVersion.requireNonNegative("车辆版本")
        if (status == AdminVehicleStatus.INACTIVE) {
            throw AdminValidationException("已停用状态仅由导入流程在车辆缺失时设置")
        }
        inTransaction { connection ->
            val category = connection.findVehicleCategoryForUpdate(vehicleId) ?: throw AdminResourceNotFoundException("车辆不存在")
            connection.requireVehicleWriteAccess(actorId, category)
            val changed = JooqConfiguration.dsl(connection).update(VEHICLES)
                .set(DSL.field("status"), status.name)
                .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).add(1))
                .set(DSL.field("updated_by"), actorId)
                .where(DSL.field("id").eq(vehicleId))
                .and(DSL.field("version").eq(expectedVersion))
                .execute()
            if (changed == 0) throw vehicleWriteFailure(connection, vehicleId)
        }
        return getVehicle(vehicleId, actorId)
    }

    fun listUsers(limit: Int, offset: Int): List<AdminUserRecord> = dataSource.connection.use { connection ->
        JooqConfiguration.dsl(connection).select(
            DSL.field("id", Long::class.java), DSL.field("username", String::class.java),
            DSL.field("role", String::class.java), DSL.field("status", String::class.java),
            DSL.field("version", Int::class.java), DSL.field("created_at", java.sql.Timestamp::class.java),
            DSL.field("updated_at", java.sql.Timestamp::class.java), DSL.field("avatar_version", Long::class.java),
            DSL.field("avatar_content", ByteArray::class.java), DSL.field("real_name", String::class.java),
            DSL.field("schedule_access_enabled", Boolean::class.java), DSL.field("update_policy", String::class.java),
            DSL.field("other_long_term_access_enabled", Boolean::class.java),
            DSL.field("resident_remarks_access_enabled", Boolean::class.java),
            DSL.field("wechat_work_order_access_enabled", Boolean::class.java),
            DSL.field("douyin_dock_enabled", Boolean::class.java),
        ).from(USERS).orderBy(DSL.field("username"), DSL.field("id"))
            .limit(limit.coerceIn(1, MAX_PAGE_SIZE)).offset(offset.coerceAtLeast(0)).fetch()
            .map { record ->
                val id = record.get(0, Long::class.java) ?: 0L
                withEffectivePermissions(AdminUserRecord(
                    id = id, username = record.get(1, String::class.java).orEmpty(),
                    role = AdminRole.valueOf(record.get(2, String::class.java) ?: "USER"),
                    status = AdminUserStatus.valueOf(record.get(3, String::class.java) ?: "ACTIVE"),
                    version = record.get(4, Int::class.java) ?: 0,
                    createdAt = record.get(5, java.sql.Timestamp::class.java)?.toInstant()?.toString(),
                    updatedAt = record.get(6, java.sql.Timestamp::class.java)?.toInstant()?.toString(),
                    avatarVersion = record.get(7, Long::class.java) ?: 0L,
                    hasAvatar = record.get(8, ByteArray::class.java) != null,
                    realName = record.get(9, String::class.java),
                    scheduleAccessEnabled = record.get(10, Boolean::class.java) ?: false,
                    updatePolicy = AdminUpdatePolicy.valueOf(record.get(11, String::class.java) ?: "OPTIONAL"),
                    otherLongTermAccessEnabled = record.get(12, Boolean::class.java) ?: false,
                    residentRemarksAccessEnabled = record.get(13, Boolean::class.java) ?: false,
                    wechatWorkOrderAccessEnabled = record.get(14, Boolean::class.java) ?: false,
                    douyinDockEnabled = record.get(15, Boolean::class.java) ?: false,
                ), authorizationRepository.effectivePermissions(connection, id))
                    .let { it.copy(role = connection.accountRole(id, it.role)) }
            }
    }

    fun createUser(command: AdminUserCreateCommand, actorId: Long): AdminUserRecord {
        command.validate()
        val userId = try {
            inTransaction { connection ->
                connection.requireAccountManager(actorId)
                val id = JooqConfiguration.dsl(connection).insertInto(USERS)
                    .columns(
                        DSL.field("username"), DSL.field("password_hash"), DSL.field("role"),
                        DSL.field("real_name"), DSL.field("schedule_access_enabled"),
                        DSL.field("update_policy"), DSL.field("created_by"), DSL.field("updated_by"),
                    )
                    .values(
                        command.username.trim(), BCrypt.hashpw(command.password, BCrypt.gensalt()),
                        command.role.compatibilityRole, command.realName?.trimToNull(),
                        command.scheduleAccessEnabled, "OPTIONAL", actorId, actorId,
                    )
                    .returning(DSL.field("id"))
                    .fetchOne(0, Long::class.java) ?: error("创建账号后未返回标识")
                connection.assignAccountRole(id, command.role, actorId)
                mapOf(
                    PermissionCode.SCHEDULE_READ to command.scheduleAccessEnabled,
                    PermissionCode.VEHICLE_LONG_TERM_READ to false,
                    PermissionCode.VEHICLE_RESIDENT_REMARKS_READ to false,
                    PermissionCode.WORKORDER_READ to false,
                ).forEach { (code, enabled) ->
                    val effect = if (enabled) PermissionEffect.ALLOW else PermissionEffect.DENY
                    authorizationRepository.upsertOverride(connection, actorId, id, code, effect)
                }
                id
            }

        } catch (exception: SQLException) {
            if (exception.sqlState == UNIQUE_VIOLATION) throw AdminValidationException("账号名称已存在")
            throw exception
        }
        return getUser(userId)
    }

    fun updateUser(userId: Long, command: AdminUserUpdateCommand, expectedVersion: Int, actorId: Long): AdminUserRecord {
        userId.requirePositive("账号标识")
        expectedVersion.requireNonNegative("账号版本")
        command.validate()
        inTransaction { connection ->
            connection.requireAccountManager(actorId)
            val row = connection.findUserForUpdate(userId) ?: throw AdminResourceNotFoundException("账号不存在")
            val existing = withEffectivePermissions(row.copy(role = connection.accountRole(userId, row.role)),
                authorizationRepository.effectivePermissions(connection, userId))
            val permissionChanges = mapOf(
                PermissionCode.SCHEDULE_READ to command.scheduleAccessEnabled,
                PermissionCode.VEHICLE_LONG_TERM_READ to command.otherLongTermAccessEnabled,
                PermissionCode.VEHICLE_RESIDENT_REMARKS_READ to command.residentRemarksAccessEnabled,
                PermissionCode.WORKORDER_READ to command.wechatWorkOrderAccessEnabled,
            ).filterValues { it != null }
            val userInfoChanged = hasUserInfoChanged(existing, command) || permissionChanges.isNotEmpty()
            if (existing.role == AdminRole.SUPER_ADMIN && existing.status == AdminUserStatus.ACTIVE &&
                (command.role != AdminRole.SUPER_ADMIN || command.status != AdminUserStatus.ACTIVE)
            ) {
                AdminPrincipalMutationGuard.requireOtherEffectiveManager(connection, userId)
            }
            command.username?.trim()?.let { username ->
                val duplicate = JooqConfiguration.dsl(connection).selectOne()
                    .from(USERS)
                    .where(DSL.field("username").eq(username).and(DSL.field("id").ne(userId)))
                    .fetchOne()
                if (duplicate != null) {
                    throw AdminValidationException("账号名称已存在")
                }
            }
            if (userId == actorId && (command.role != AdminRole.SUPER_ADMIN || command.status != AdminUserStatus.ACTIVE)) {
                throw AdminValidationException("不能停用或降级当前登录超级管理员账号")
            }
            val changed = JooqConfiguration.dsl(connection)
                .update(USERS)
                .set(DSL.field("username", String::class.java), DSL.coalesce(DSL.inline(command.username?.trim()), DSL.field("username", String::class.java)))
                .set(
                    DSL.field("password_hash", String::class.java),
                    DSL.coalesce(
                        DSL.inline(command.password?.let { BCrypt.hashpw(it, BCrypt.gensalt()) }),
                        DSL.field("password_hash", String::class.java),
                    ),
                )
                .set(DSL.field("real_name", String::class.java), DSL.coalesce(DSL.inline(command.realName?.trim()), DSL.field("real_name", String::class.java)))
                .set(DSL.field("role", String::class.java), command.role.compatibilityRole)
                .set(DSL.field("status", String::class.java), command.status.name)
                .set(
                    DSL.field("schedule_access_enabled", Boolean::class.java),
                    DSL.coalesce(DSL.inline(command.scheduleAccessEnabled), DSL.field("schedule_access_enabled", Boolean::class.java)),
                )
                .set(
                    DSL.field("update_policy", String::class.java),
                    DSL.coalesce(DSL.inline(command.updatePolicy?.name), DSL.field("update_policy", String::class.java)),
                )
                .set(
                    DSL.field("other_long_term_access_enabled", Boolean::class.java),
                    DSL.coalesce(DSL.inline(command.otherLongTermAccessEnabled), DSL.field("other_long_term_access_enabled", Boolean::class.java)),
                )
                .set(
                    DSL.field("resident_remarks_access_enabled", Boolean::class.java),
                    DSL.coalesce(DSL.inline(command.residentRemarksAccessEnabled), DSL.field("resident_remarks_access_enabled", Boolean::class.java)),
                )
                .set(
                    DSL.field("douyin_dock_enabled", Boolean::class.java),
                    DSL.coalesce(DSL.inline(command.douyinDockEnabled), DSL.field("douyin_dock_enabled", Boolean::class.java)),
                )
                .set(
                    DSL.field("wechat_work_order_access_enabled", Boolean::class.java),
                    DSL.coalesce(DSL.inline(command.wechatWorkOrderAccessEnabled), DSL.field("wechat_work_order_access_enabled", Boolean::class.java)),
                )
                .set(
                    DSL.field("auth_version", Long::class.java),
                    DSL.field("auth_version", Long::class.java).plus(DSL.`when`(DSL.inline(userInfoChanged), 1).otherwise(0)),
                )
                .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).plus(1))
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .where(DSL.field("id", Long::class.java).eq(userId).and(DSL.field("version", Int::class.java).eq(expectedVersion)))
                .execute()
            if (changed == 0) throw AdminConflictException("账号已被其他管理员修改，请刷新后重试")
            if (userInfoChanged) connection.revokeUserSessions(userId)
            if (existing.role != command.role) connection.assignAccountRole(userId, command.role, actorId)
            permissionChanges.forEach { (code, enabled) ->
                authorizationRepository.upsertOverride(connection, actorId, userId, code, if (enabled == true) PermissionEffect.ALLOW else PermissionEffect.DENY)
            }
        }
        return getUser(userId)
    }

    fun updateUserAvatar(userId: Long, avatar: AvatarUpload, expectedVersion: Int, actorId: Long): AdminUserRecord {
        userId.requirePositive("账号标识")
        expectedVersion.requireNonNegative("账号版本")
        inTransaction { connection ->
            connection.requirePrimaryAdministrator(actorId)
            val changed = JooqConfiguration.dsl(connection)
                .update(USERS)
                .set(DSL.field("avatar_content", ByteArray::class.java), avatar.content)
                .set(DSL.field("avatar_content_type", String::class.java), avatar.contentType)
                .set(
                    DSL.field("avatar_version", Long::class.java),
                    DSL.field("avatar_version", Long::class.java).plus(1),
                )
                .set(
                    DSL.field("auth_version", Long::class.java),
                    DSL.field("auth_version", Long::class.java).plus(1),
                )
                .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).plus(1))
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .where(DSL.field("id", Long::class.java).eq(userId).and(DSL.field("version", Int::class.java).eq(expectedVersion)))
                .execute()
            if (changed == 0) throw AdminConflictException("账号已被其他管理员修改，请刷新后重试")
            connection.revokeUserSessions(userId)
        }
        return getUser(userId)
    }

    fun deleteUserAvatar(userId: Long, expectedVersion: Int, actorId: Long): AdminUserRecord {
        userId.requirePositive("账号标识")
        expectedVersion.requireNonNegative("账号版本")
        inTransaction { connection ->
            connection.requirePrimaryAdministrator(actorId)
            val changed = JooqConfiguration.dsl(connection)
                .update(USERS)
                .setNull(DSL.field("avatar_content", ByteArray::class.java))
                .setNull(DSL.field("avatar_content_type", String::class.java))
                .set(
                    DSL.field("avatar_version", Long::class.java),
                    DSL.field("avatar_version", Long::class.java).plus(1),
                )
                .set(
                    DSL.field("auth_version", Long::class.java),
                    DSL.field("auth_version", Long::class.java).plus(1),
                )
                .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).plus(1))
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .where(DSL.field("id", Long::class.java).eq(userId).and(DSL.field("version", Int::class.java).eq(expectedVersion)))
                .execute()
            if (changed == 0) throw AdminConflictException("账号已被其他管理员修改，请刷新后重试")
            connection.revokeUserSessions(userId)
        }
        return getUser(userId)
    }

    fun userAvatar(userId: Long): AdminAvatarContent? = dataSource.connection.use { connection ->
        val row = JooqConfiguration.dsl(connection).select(
            DSL.field("avatar_content", ByteArray::class.java), DSL.field("avatar_content_type", String::class.java),
        ).from(USERS).where(DSL.field("id").eq(userId.requirePositive("账号标识"))).fetchOne()
            ?: throw AdminResourceNotFoundException("账号不存在")
        row.get(0, ByteArray::class.java)?.let { AdminAvatarContent(it, row.get(1, String::class.java)) }
    }

    fun listImportBatches(limit: Int, offset: Int): List<AdminImportBatchSummary> = dataSource.connection.use { connection ->
        JooqConfiguration.dsl(connection)
            .select(
                DSL.field("id", Long::class.java),
                DSL.field("source_file_name", String::class.java),
                DSL.field("status", String::class.java),
                DSL.field("total_rows", Int::class.java),
                DSL.field("valid_rows", Int::class.java),
                DSL.field("duplicate_rows", Int::class.java),
                DSL.field("error_rows", Int::class.java),
                DSL.field("version", Int::class.java),
                DSL.field("created_at", java.sql.Timestamp::class.java),
                DSL.field("published_at", java.sql.Timestamp::class.java),
                DSL.field("rollback_at", java.sql.Timestamp::class.java),
            )
            .from(IMPORT_BATCHES)
            .orderBy(DSL.field("created_at").desc(), DSL.field("id").desc())
            .limit(limit.coerceIn(1, MAX_PAGE_SIZE)).offset(offset.coerceAtLeast(0))
            .fetch()
            .map { result ->
                AdminImportBatchSummary(
                    id = result.get("id", Long::class.java)!!,
                    sourceFileName = result.get("source_file_name", String::class.java)!!,
                    status = result.get("status", String::class.java)!!,
                    totalRows = result.get("total_rows", Int::class.java) ?: 0,
                    validRows = result.get("valid_rows", Int::class.java) ?: 0,
                    duplicateRows = result.get("duplicate_rows", Int::class.java) ?: 0,
                    errorRows = result.get("error_rows", Int::class.java) ?: 0,
                    version = result.get("version", Int::class.java) ?: 0,
                    createdAt = result.get("created_at", java.sql.Timestamp::class.java).toIsoString(),
                    publishedAt = result.get("published_at", java.sql.Timestamp::class.java).toIsoString(),
                    rollbackAt = result.get("rollback_at", java.sql.Timestamp::class.java).toIsoString(),
                )
            }
    }

    fun listAuditEntries(filter: AdminAuditFilter, limit: Int, offset: Int): AdminAuditPage = dataSource.connection.use { connection ->
        val normalizedFilter = filter.normalized()
        val items = connection.queryAuditEntries(normalizedFilter, limit, offset)
        val summary = connection.queryAuditSummary(normalizedFilter)
        val actors = connection.queryAuditActors(normalizedFilter.copy(actorId = null, actionType = null))
        val actionTypes = connection.queryAuditActionTypes(normalizedFilter.copy(actionType = null))
        AdminAuditPage(items, summary, actors, actionTypes)
    }

    private fun getUser(userId: Long): AdminUserRecord = dataSource.connection.use { connection ->
        val row = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("id", Long::class.java),
                DSL.field("username", String::class.java),
                DSL.field("role", String::class.java),
                DSL.field("status", String::class.java),
                DSL.field("version", Int::class.java),
                DSL.field("created_at", java.sql.Timestamp::class.java),
                DSL.field("updated_at", java.sql.Timestamp::class.java),
                DSL.field("avatar_version", Long::class.java),
                DSL.field("avatar_content", ByteArray::class.java),
                DSL.field("real_name", String::class.java),
                DSL.field("schedule_access_enabled", Boolean::class.java),
                DSL.field("update_policy", String::class.java),
                DSL.field("other_long_term_access_enabled", Boolean::class.java),
                DSL.field("resident_remarks_access_enabled", Boolean::class.java),
                DSL.field("wechat_work_order_access_enabled", Boolean::class.java),
                DSL.field("douyin_dock_enabled", Boolean::class.java),
            )
            .from(USERS)
            .where(DSL.field("id", Long::class.java).eq(userId))
            .fetchOne() ?: throw AdminResourceNotFoundException("账号不存在")
        val user = row.toUserRecord()
        withEffectivePermissions(user.copy(role = connection.accountRole(userId, user.role)),
            authorizationRepository.effectivePermissions(connection, userId))
    }

    private fun Connection.requireVehicleWriteAccess(actorId: Long, vararg categories: VehicleCategory) {
        if (VehicleCategory.OTHER_LONG_TERM in categories && !vehicleAccessScope(actorId).otherLongTermAccessEnabled) {
            throw AdminPermissionException("没有其他长期通行车辆访问权限")
        }
    }

    private fun upsertProfiles(connection: Connection, vehicleId: Long, command: AdminVehicleCommand, actorId: Long) {
        val dsl = JooqConfiguration.dsl(connection)
        command.residentProfile?.let { profile ->
            val canEditRemarks = connection.vehicleAccessScope(actorId).residentRemarksAccessEnabled
            if (!canEditRemarks && profile.remarks.trimToNull() != null) throw AdminPermissionException("没有村民车辆备注访问权限")
            val table = RESIDENT_PROFILES
            dsl.insertInto(table)
                .set(DSL.field("vehicle_id", Long::class.java), vehicleId)
                .set(DSL.field("owner_name", String::class.java), profile.ownerName.trim())
                .set(DSL.field("identity_card_number", String::class.java), profile.identityCardNumber.trim())
                .set(DSL.field("contact_phone", String::class.java), profile.contactPhone.trimToNull())
                .set(DSL.field("remarks", String::class.java), profile.remarks.trimToNull())
                .set(DSL.field("created_by", Long::class.java), actorId)
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .onConflict(DSL.field("vehicle_id"))
                .doUpdate()
                .set(DSL.field("owner_name", String::class.java), DSL.excluded(DSL.field("owner_name", String::class.java)))
                .set(DSL.field("identity_card_number", String::class.java), DSL.excluded(DSL.field("identity_card_number", String::class.java)))
                .set(DSL.field("contact_phone", String::class.java), DSL.excluded(DSL.field("contact_phone", String::class.java)))
                .set(DSL.field("remarks", String::class.java), if (canEditRemarks) DSL.excluded(DSL.field("remarks", String::class.java))
                    else DSL.field("resident_profiles.remarks", String::class.java))
                .set(DSL.field("version", Int::class.java), DSL.field("resident_profiles.version", Int::class.java).plus(1))
                .set(DSL.field("updated_by", Long::class.java), DSL.excluded(DSL.field("updated_by", Long::class.java)))
                .execute()
            dsl.deleteFrom(LONG_TERM_PROFILES).where(DSL.field("vehicle_id").eq(vehicleId)).execute()
        }
        command.longTermProfile?.let { profile ->
            val table = LONG_TERM_PROFILES
            dsl.insertInto(table)
                .set(DSL.field("vehicle_id", Long::class.java), vehicleId)
                .set(DSL.field("organization_name", String::class.java), profile.organizationName.trimToNull())
                .set(DSL.field("pass_holder", String::class.java), profile.passHolder.trimToNull())
                .set(DSL.field("passage_details", String::class.java), profile.passageDetails.trimToNull())
                .set(DSL.field("remarks", String::class.java), profile.remarks.trimToNull())
                .set(DSL.field("created_by", Long::class.java), actorId)
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .onConflict(DSL.field("vehicle_id"))
                .doUpdate()
                .set(DSL.field("organization_name", String::class.java), DSL.excluded(DSL.field("organization_name", String::class.java)))
                .set(DSL.field("pass_holder", String::class.java), DSL.excluded(DSL.field("pass_holder", String::class.java)))
                .set(DSL.field("passage_details", String::class.java), DSL.excluded(DSL.field("passage_details", String::class.java)))
                .set(DSL.field("remarks", String::class.java), DSL.excluded(DSL.field("remarks", String::class.java)))
                .set(DSL.field("version", Int::class.java), DSL.field("long_term_profiles.version", Int::class.java).plus(1))
                .set(DSL.field("updated_by", Long::class.java), DSL.excluded(DSL.field("updated_by", Long::class.java)))
                .execute()
            dsl.deleteFrom(RESIDENT_PROFILES).where(DSL.field("vehicle_id").eq(vehicleId)).execute()
        }
    }

    private fun vehicleWriteFailure(connection: Connection, vehicleId: Long): RuntimeException =
        if (
            JooqConfiguration.dsl(connection).selectOne().from(VEHICLES)
                .where(DSL.field("id").eq(vehicleId)).fetchOne() != null
        ) {
            AdminConflictException("车辆已被其他管理员修改，请刷新后重试")
        } else {
            AdminResourceNotFoundException("车辆不存在")
        }

    private fun <T> inTransaction(block: (Connection) -> T): T = JooqConfiguration.transaction(dataSource, block)

    private fun org.jooq.Record.toVehicleListItem(): AdminVehicleListItem = AdminVehicleListItem(
        id = get("id", Long::class.java)!!,
        plateNumber = get("plate_number", String::class.java)!!,
        category = VehicleCategory.valueOf(get("category", String::class.java)!!),
        status = AdminVehicleStatus.valueOf(get("status", String::class.java)!!),
        version = get("version", Int::class.java)!!,
        vehicleType = get("vehicle_type", String::class.java),
    )

    private fun Connection.vehicleAccessScope(actorId: Long): VehicleAccessScope {
        val effective = authorization.effectivePermissions(actorId)
        return VehicleAccessScope(
            otherLongTermAccessEnabled = PermissionCode.VEHICLE_LONG_TERM_READ in effective,
            residentRemarksAccessEnabled = PermissionCode.VEHICLE_RESIDENT_REMARKS_READ in effective,
        )
    }

    private fun org.jooq.Record.toVehicleRecord(): AdminVehicleRecord = AdminVehicleRecord(
        id = get("id", Long::class.java)!!,
        plateNumber = get("plate_number", String::class.java)!!,
        normalizedPlate = get("normalized_plate", String::class.java)!!,
        category = VehicleCategory.valueOf(get("category", String::class.java)!!),
        status = AdminVehicleStatus.valueOf(get("status", String::class.java)!!),
        version = get("version", Int::class.java)!!,
        vehicleType = get("vehicle_type", String::class.java),
        attributes = Json.parseToJsonElement(get("attributes", String::class.java)!!).let { it as? JsonObject ?: JsonObject(emptyMap()) },
        residentProfile = get("resident_profile_id", Long::class.java)?.let {
            AdminResidentProfile(
                ownerName = get("owner_name", String::class.java).orEmpty(),
                identityCardNumber = get("identity_card_number", String::class.java).orEmpty(),
                contactPhone = get("contact_phone", String::class.java),
                remarks = get("resident_remarks", String::class.java),
            )
        },
        longTermProfile = get("long_term_profile_id", Long::class.java)?.let {
            AdminLongTermProfile(
                organizationName = get("organization_name", String::class.java),
                passHolder = get("pass_holder", String::class.java),
                passageDetails = get("passage_details", String::class.java),
                remarks = get("long_term_remarks", String::class.java),
            )
        },
    )

    private fun org.jooq.Record.toUserRecord(): AdminUserRecord = AdminUserRecord(
        id = get("id", Long::class.java)!!,
        username = get("username", String::class.java)!!,
        role = AdminRole.valueOf(get("role", String::class.java)!!),
        status = AdminUserStatus.valueOf(get("status", String::class.java)!!),
        version = get("version", Int::class.java)!!,
        createdAt = get("created_at", java.sql.Timestamp::class.java).toIsoString(),
        updatedAt = get("updated_at", java.sql.Timestamp::class.java).toIsoString(),
        avatarVersion = get("avatar_version", Long::class.java) ?: 0L,
        hasAvatar = get("avatar_content", ByteArray::class.java) != null,
        realName = get("real_name", String::class.java),
        scheduleAccessEnabled = get("schedule_access_enabled", Boolean::class.java) ?: false,
        updatePolicy = AdminUpdatePolicy.valueOf(get("update_policy", String::class.java)!!),
        otherLongTermAccessEnabled = get("other_long_term_access_enabled", Boolean::class.java) ?: false,
        residentRemarksAccessEnabled = get("resident_remarks_access_enabled", Boolean::class.java) ?: false,
        wechatWorkOrderAccessEnabled = get("wechat_work_order_access_enabled", Boolean::class.java) ?: false,
        douyinDockEnabled = get("douyin_dock_enabled", Boolean::class.java) ?: false,
    )

    private fun Connection.findUserForUpdate(userId: Long): AdminUserRecord? =
        JooqConfiguration.dsl(this)
            .select(
                DSL.field("id", Long::class.java),
                DSL.field("username", String::class.java),
                DSL.field("role", String::class.java),
                DSL.field("status", String::class.java),
                DSL.field("version", Int::class.java),
                DSL.field("created_at", java.sql.Timestamp::class.java),
                DSL.field("updated_at", java.sql.Timestamp::class.java),
                DSL.field("avatar_version", Long::class.java),
                DSL.field("avatar_content", ByteArray::class.java),
                DSL.field("real_name", String::class.java),
                DSL.field("schedule_access_enabled", Boolean::class.java),
                DSL.field("update_policy", String::class.java),
                DSL.field("other_long_term_access_enabled", Boolean::class.java),
                DSL.field("resident_remarks_access_enabled", Boolean::class.java),
                DSL.field("wechat_work_order_access_enabled", Boolean::class.java),
                DSL.field("douyin_dock_enabled", Boolean::class.java),
            )
            .from(USERS)
            .where(DSL.field("id", Long::class.java).eq(userId))
            .forUpdate()
            .fetchOne()
            ?.toUserRecord()

    private fun Connection.findVehicleCategoryForUpdate(vehicleId: Long): VehicleCategory? =
        JooqConfiguration.dsl(this).select(DSL.field("category", String::class.java))
            .from(VEHICLES)
            .where(DSL.field("id").eq(vehicleId))
            .forUpdate()
            .fetchOne(0, String::class.java)
            ?.let { VehicleCategory.valueOf(it) }

    private fun Connection.requirePrimaryAdministrator(actorId: Long) {
        if (!isPrimaryAdministrator(actorId)) throw AdminPermissionException("没有账号权限管理能力")
    }

    private fun Connection.revokeUserSessions(userId: Long) {
        JooqConfiguration.dsl(this)
            .update(REFRESH_SESSIONS)
            .set(DSL.field("revoked_at"), DSL.currentTimestamp())
            .where(DSL.field("user_id").eq(userId).and(DSL.field("revoked_at").isNull))
            .execute()
    }

    private fun Connection.requireAccountManager(actorId: Long) {
        AdminPrincipalMutationGuard.acquire(this)
        if (!AdminPrincipalMutationGuard.isMappedSuperAdmin(this, actorId) ||
            PermissionCode.ADMIN_USERS_MANAGE !in authorizationRepository.effectivePermissions(this, actorId)) {
            throw AdminPermissionException("仅超级管理员可以维护账号")
        }
    }

    private fun Connection.accountRole(userId: Long, fallback: AdminRole): AdminRole =
        JooqConfiguration.dsl(this).select(DSL.field("role_code", String::class.java))
            .from(DSL.table("user_roles")).where(DSL.field("user_id", Long::class.java).eq(userId))
            .fetchOne(0, String::class.java)?.let(AdminRole::valueOf) ?: fallback

    private fun Connection.assignAccountRole(userId: Long, role: AdminRole, actorId: Long) {
        val user = DSL.field("user_id", Long::class.java)
        val code = DSL.field("role_code", String::class.java)
        val assignedBy = DSL.field("assigned_by", Long::class.java)
        JooqConfiguration.dsl(this).insertInto(DSL.table("user_roles"))
            .set(user, userId).set(code, role.name).set(assignedBy, actorId)
            .onConflict(user).doUpdate().set(code, role.name).set(assignedBy, actorId)
            .set(DSL.field("assigned_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
            .execute()
    }

    private fun Connection.queryAuditEntries(filter: AdminAuditFilter, limit: Int, offset: Int): List<AdminAuditEntry> {
        val dsl = JooqConfiguration.dsl(this)
        val audit = AUDIT_LOGS.`as`("a")
        val users = USERS.`as`("u")
        return dsl.select(
                DSL.field("a.id", Long::class.java).`as`("id"),
                DSL.field("u.username", String::class.java).`as`("username"),
                DSL.field("a.action_type", String::class.java).`as`("action_type"),
                DSL.field("a.target_type", String::class.java).`as`("target_type"),
                DSL.field("a.target_id", Long::class.java).`as`("target_id"),
                DSL.field("a.result_status", String::class.java).`as`("result_status"),
                DSL.field("a.created_at", java.sql.Timestamp::class.java).`as`("created_at"),
            )
            .from(audit)
            .leftJoin(users).on(DSL.field("u.id", Long::class.java).eq(DSL.field("a.actor_id", Long::class.java)))
            .where(filter.auditCondition())
            .orderBy(DSL.field("a.created_at").desc(), DSL.field("a.id").desc())
            .limit(limit.coerceIn(1, MAX_PAGE_SIZE))
            .offset(offset.coerceAtLeast(0))
            .fetch()
            .map { it.toAuditEntry() }
    }

    private fun Connection.queryAuditSummary(filter: AdminAuditFilter): AdminAuditSummary =
        JooqConfiguration.dsl(this).select(
                DSL.count().`as`("total"),
                DSL.count().filterWhere(DSL.field("a.result_status", String::class.java).eq("SUCCESS")).`as`("success_count"),
                DSL.count().filterWhere(DSL.field("a.result_status", String::class.java).`in`("FAILURE", "DENIED")).`as`("abnormal_count"),
                DSL.countDistinct(DSL.field("a.actor_id")).`as`("active_actor_count"),
            )
            .from(AUDIT_LOGS.`as`("a"))
            .leftJoin(USERS.`as`("u")).on(DSL.field("u.id", Long::class.java).eq(DSL.field("a.actor_id", Long::class.java)))
            .where(filter.auditCondition())
            .fetchOne()
            ?.let { result ->
                AdminAuditSummary(
                    total = result.get("total", Int::class.java) ?: 0,
                    successCount = result.get("success_count", Int::class.java) ?: 0,
                    abnormalCount = result.get("abnormal_count", Int::class.java) ?: 0,
                    activeActorCount = result.get("active_actor_count", Int::class.java) ?: 0,
                )
            } ?: AdminAuditSummary(0, 0, 0, 0)

    private fun Connection.queryAuditActors(filter: AdminAuditFilter): List<AdminAuditActor> =
        JooqConfiguration.dsl(this).select(
                DSL.field("a.actor_id", Long::class.java).`as`("id"),
                DSL.field("u.username", String::class.java).`as`("username"),
            )
            .from(AUDIT_LOGS.`as`("a"))
            .leftJoin(USERS.`as`("u")).on(DSL.field("u.id", Long::class.java).eq(DSL.field("a.actor_id", Long::class.java)))
            .where(filter.auditCondition())
            .and(DSL.field("a.actor_id", Long::class.java).isNotNull)
            .groupBy(DSL.field("a.actor_id"), DSL.field("u.username"))
            .orderBy(DSL.field("u.username"), DSL.field("a.actor_id"))
            .fetch()
            .map { AdminAuditActor(it.get("id", Long::class.java)!!, it.get("username", String::class.java)) }

    private fun Connection.queryAuditActionTypes(filter: AdminAuditFilter): List<String> =
        JooqConfiguration.dsl(this).select(DSL.field("a.action_type", String::class.java))
            .from(AUDIT_LOGS.`as`("a"))
            .leftJoin(USERS.`as`("u")).on(DSL.field("u.id", Long::class.java).eq(DSL.field("a.actor_id", Long::class.java)))
            .where(filter.auditCondition())
            .groupBy(DSL.field("a.action_type"))
            .orderBy(DSL.field("a.action_type"))
            .fetch(0, String::class.java)
            .filterNotNull()

    private fun org.jooq.Record.toAuditEntry(): AdminAuditEntry = AdminAuditEntry(
        id = get("id", Long::class.java)!!,
        actorUsername = get("username", String::class.java),
        actionType = get("action_type", String::class.java)!!,
        targetType = get("target_type", String::class.java)!!,
        targetId = get("target_id", Long::class.java),
        resultStatus = get("result_status", String::class.java)!!,
        createdAt = get("created_at", java.sql.Timestamp::class.java).toIsoString().orEmpty(),
    )

    private fun AdminAuditFilter.auditCondition(): org.jooq.Condition {
        var condition = DSL.noCondition()
        range.intervalLiteral?.let { literal ->
            condition = condition.and(
                DSL.condition("a.created_at >= now() - INTERVAL '${literal.replace("'", "''")}'"),
            )
        }
        actorId?.let { condition = condition.and(DSL.field("a.actor_id", Long::class.java).eq(it)) }
        actionType?.let { condition = condition.and(DSL.field("a.action_type", String::class.java).eq(it)) }
        when (result) {
            AdminAuditResult.SUCCESS -> condition = condition.and(DSL.field("a.result_status", String::class.java).eq("SUCCESS"))
            AdminAuditResult.ABNORMAL -> condition = condition.and(DSL.field("a.result_status", String::class.java).`in`("FAILURE", "DENIED"))
            AdminAuditResult.ALL -> Unit
        }
        keyword?.let { raw ->
            condition = condition.and(
                DSL.field("u.username", String::class.java).containsIgnoreCase(raw)
                    .or(DSL.field("a.action_type", String::class.java).containsIgnoreCase(raw))
                    .or(DSL.field("a.target_type", String::class.java).containsIgnoreCase(raw))
                    .or(DSL.field("CAST(a.target_id AS TEXT)", String::class.java).containsIgnoreCase(raw)),
            )
        }
        return condition
    }

    private fun SQLException.toAdminException(): RuntimeException = when (sqlState) {
        UNIQUE_VIOLATION -> AdminValidationException("启用状态下的规范化车牌已存在")
        else -> AdminPersistenceException("管理数据操作失败", this)
    }

    private companion object {
        const val MAX_PAGE_SIZE = 200
        const val UNIQUE_VIOLATION = "23505"

    }
}

internal fun hasUserInfoChanged(existing: AdminUserRecord, command: AdminUserUpdateCommand): Boolean {
    val usernameChanged = command.username?.trim()?.let { it != existing.username } == true
    val realNameChanged = command.realName?.trim()?.let { it != existing.realName } == true
    val roleOrStatusChanged = command.role != existing.role || command.status != existing.status
    return usernameChanged || command.password != null || realNameChanged || roleOrStatusChanged ||
        command.scheduleAccessEnabled?.let { it != existing.scheduleAccessEnabled } == true ||
        command.updatePolicy?.let { it != existing.updatePolicy } == true ||
        command.otherLongTermAccessEnabled?.let { it != existing.otherLongTermAccessEnabled } == true ||
        command.residentRemarksAccessEnabled?.let { it != existing.residentRemarksAccessEnabled } == true ||
        command.douyinDockEnabled?.let { it != existing.douyinDockEnabled } == true ||
        command.wechatWorkOrderAccessEnabled?.let { it != existing.wechatWorkOrderAccessEnabled } == true
}

internal data class AdminVehicleCommand(
    val plateNumber: String,
    val category: VehicleCategory,
    val vehicleType: String?,
    val status: AdminVehicleStatus,
    val attributes: JsonObject,
    val residentProfile: AdminResidentProfile?,
    val longTermProfile: AdminLongTermProfile?,
)

internal data class AdminVehicleCreationCapabilities(
    val creatableCategories: List<VehicleCategory>,
    val canChangeVehicleCategory: Boolean,
)

internal data class AdminDashboardSummary(
    val vehicleCount: Int,
    val userCount: Int,
    val importBatchCount: Int,
    val isPrimaryAdministrator: Boolean,
    val showSchedulePlanner: Boolean,
    val showWechatSync: Boolean,
    val canReadUsers: Boolean,
    val canReadAudit: Boolean,
    val updatedAt: Instant,
)

internal object AdminVehicleCreationPolicy {
    fun capabilities(isPrimaryAdministrator: Boolean): AdminVehicleCreationCapabilities =
        AdminVehicleCreationCapabilities(
            creatableCategories = if (isPrimaryAdministrator) VehicleCategory.entries else listOf(VehicleCategory.OTHER_LONG_TERM),
            canChangeVehicleCategory = isPrimaryAdministrator,
        )

    fun requireCreationAllowed(isPrimaryAdministrator: Boolean, category: VehicleCategory) {
        if (category != VehicleCategory.OTHER_LONG_TERM && !isPrimaryAdministrator) {
            throw AdminValidationException("仅管理员账号可以手工新增五类正式车辆")
        }
    }

    fun requireUpdateAllowed(
        isPrimaryAdministrator: Boolean,
        originalCategory: VehicleCategory,
        requestedCategory: VehicleCategory,
    ) {
        if (originalCategory != requestedCategory && !isPrimaryAdministrator) {
            throw AdminValidationException("仅管理员账号可以修改车辆类别")
        }
    }
}


internal data class AdminVehicleListItem(
    val id: Long,
    val plateNumber: String,
    val category: VehicleCategory,
    val status: AdminVehicleStatus,
    val version: Int,
    val vehicleType: String?,
)

internal data class AdminVehiclePage(
    val items: List<AdminVehicleListItem>,
    val total: Int,
)

internal data class AdminVehicleRecord(
    val id: Long,
    val plateNumber: String,
    val normalizedPlate: String,
    val category: VehicleCategory,
    val status: AdminVehicleStatus,
    val version: Int,
    val vehicleType: String?,
    val attributes: JsonObject,
    val residentProfile: AdminResidentProfile?,
    val longTermProfile: AdminLongTermProfile?,
)

internal fun AdminVehicleRecord.visibleTo(accessScope: VehicleAccessScope): AdminVehicleRecord = copy(
    vehicleType = vehicleType.takeIf { canViewVehicleDetail(category, accessScope) },
    attributes = attributes.takeIf { canViewVehicleDetail(category, accessScope) } ?: JsonObject(emptyMap()),
    residentProfile = residentProfile?.let { profile ->
        if (canViewVehicleDetail(category, accessScope)) {
            profile.copy(remarks = profile.remarks.takeIf { accessScope.residentRemarksAccessEnabled })
        } else {
            null
        }
    },
    longTermProfile = longTermProfile.takeIf { canViewVehicleDetail(category, accessScope) },
)

internal data class AdminResidentProfile(
    val ownerName: String,
    val identityCardNumber: String,
    val contactPhone: String?,
    val remarks: String?,
)

internal data class AdminLongTermProfile(
    val organizationName: String?,
    val passHolder: String?,
    val passageDetails: String?,
    val remarks: String?,
)

internal enum class AdminVehicleStatus { ACTIVE, STRICT_CHECK, BLACKLISTED, INACTIVE, DELETED }
internal enum class AdminRole(val compatibilityRole: String) { ADMIN("ADMIN"), USER("USER"), SUPER_ADMIN("ADMIN") }
internal enum class AdminUserStatus { ACTIVE, DISABLED }

internal enum class AdminUpdatePolicy { OPTIONAL, FORCED }

internal data class AdminUserCreateCommand(
    val username: String,
    val password: String,
    val role: AdminRole,
    val realName: String? = null,
    val scheduleAccessEnabled: Boolean = false,
)

internal data class AdminUserUpdateCommand(
    val role: AdminRole,
    val status: AdminUserStatus,
    val username: String? = null,
    val password: String? = null,
    val realName: String? = null,
    val scheduleAccessEnabled: Boolean? = null,
    val updatePolicy: AdminUpdatePolicy? = null,
    val otherLongTermAccessEnabled: Boolean? = null,
    val residentRemarksAccessEnabled: Boolean? = null,
    val wechatWorkOrderAccessEnabled: Boolean? = null,
    val douyinDockEnabled: Boolean? = null,
)

internal data class AdminUserRecord(
    val id: Long,
    val username: String,
    val role: AdminRole,
    val status: AdminUserStatus,
    val version: Int,
    val createdAt: String?,
    val updatedAt: String?,
    val avatarVersion: Long,
    val hasAvatar: Boolean,
    val realName: String?,
    val scheduleAccessEnabled: Boolean,
    val updatePolicy: AdminUpdatePolicy = AdminUpdatePolicy.OPTIONAL,
    val otherLongTermAccessEnabled: Boolean = true,
    val residentRemarksAccessEnabled: Boolean = true,
    val wechatWorkOrderAccessEnabled: Boolean = false,
    val douyinDockEnabled: Boolean = false,
)

internal fun withEffectivePermissions(
    user: AdminUserRecord,
    permissions: Set<com.jaydocoder.plateview.server.auth.PermissionCode>,
): AdminUserRecord = user.copy(
    scheduleAccessEnabled = com.jaydocoder.plateview.server.auth.PermissionCode.SCHEDULE_READ in permissions,
    otherLongTermAccessEnabled = com.jaydocoder.plateview.server.auth.PermissionCode.VEHICLE_LONG_TERM_READ in permissions,
    residentRemarksAccessEnabled = com.jaydocoder.plateview.server.auth.PermissionCode.VEHICLE_RESIDENT_REMARKS_READ in permissions,
    wechatWorkOrderAccessEnabled = com.jaydocoder.plateview.server.auth.PermissionCode.WORKORDER_READ in permissions,
)

internal data class AdminAvatarContent(val content: ByteArray, val contentType: String)

internal data class AdminImportBatchSummary(
    val id: Long,
    val sourceFileName: String,
    val status: String,
    val totalRows: Int,
    val validRows: Int,
    val duplicateRows: Int,
    val errorRows: Int,
    val version: Int,
    val createdAt: String?,
    val publishedAt: String?,
    val rollbackAt: String?,
)

internal data class AdminAuditEntry(
    val id: Long,
    val actorUsername: String?,
    val actionType: String,
    val targetType: String,
    val targetId: Long?,
    val resultStatus: String,
    val createdAt: String,
)

internal data class AdminAuditPage(
    val items: List<AdminAuditEntry>,
    val summary: AdminAuditSummary,
    val actors: List<AdminAuditActor>,
    val actionTypes: List<String>,
)

internal data class AdminAuditSummary(
    val total: Int,
    val successCount: Int,
    val abnormalCount: Int,
    val activeActorCount: Int,
)

internal data class AdminAuditActor(
    val id: Long,
    val username: String?,
)

internal data class AdminAuditFilter(
    val range: AdminAuditRange = AdminAuditRange.THIRTY_DAYS,
    val actorId: Long? = null,
    val actionType: String? = null,
    val result: AdminAuditResult = AdminAuditResult.ALL,
    val keyword: String? = null,
) {
    fun normalized(): AdminAuditFilter = copy(
        actorId = actorId?.requirePositive("审计操作人标识"),
        actionType = actionType?.trim()?.takeIf(String::isNotEmpty)?.also {
            if (it.length > 128) throw AdminValidationException("审计操作类型长度超过128个字符")
        },
        keyword = keyword?.trim()?.takeIf(String::isNotEmpty)?.also {
            if (it.length > 128) throw AdminValidationException("审计关键词长度超过128个字符")
        },
    )
}

internal enum class AdminAuditRange(val requestValue: String, val intervalLiteral: String?) {
    DAY("24h", "24 hours"),
    WEEK("7d", "7 days"),
    THIRTY_DAYS("30d", "30 days"),
    ALL("all", null),
    ;

    companion object {
        fun fromRequest(value: String?): AdminAuditRange = entries.firstOrNull {
            it.requestValue == (value ?: THIRTY_DAYS.requestValue)
        } ?: throw AdminValidationException("审计时间范围无效")
    }
}

internal enum class AdminAuditResult {
    ALL,
    SUCCESS,
    ABNORMAL,
    ;

    companion object {
        fun fromRequest(value: String?): AdminAuditResult = value?.let {
            entries.firstOrNull { result -> result.name == it }
                ?: throw AdminValidationException("审计结果筛选无效")
        } ?: ALL
    }
}

internal class AdminResourceNotFoundException(message: String) : RuntimeException(message)
internal class AdminPermissionException(message: String) : RuntimeException(message)
internal class AdminValidationException(message: String) : RuntimeException(message)
internal class AdminConflictException(message: String) : RuntimeException(message)
internal class AdminPersistenceException(message: String, cause: Throwable) : RuntimeException(message, cause)

internal fun AdminVehicleCommand.validate() {
    val normalizedPlate = normalizePlate(plateNumber)
    if (normalizedPlate.isBlank() || normalizedPlate.length > 32) throw AdminValidationException("车牌号格式无效")
    if (vehicleType.trimToNull()?.length ?: 0 > 128) throw AdminValidationException("车辆类型长度超过128个字符")
    if (attributes.keys.any { it !in ALLOWED_ATTRIBUTE_KEYS }) throw AdminValidationException("存在不支持的车辆附加字段")
    attributes.forEach { (_, value) ->
        val content = (value as? JsonPrimitive)?.contentOrNull
            ?: throw AdminValidationException("车辆附加字段必须为文本")
        if (content.length > 255) throw AdminValidationException("车辆附加字段长度超过255个字符")
    }
    if (category == VehicleCategory.RESIDENT) {
        val profile = residentProfile ?: throw AdminValidationException("村民车辆必须填写姓名和身份证号")
        if (longTermProfile != null || profile.ownerName.isBlank() || profile.identityCardNumber.isBlank()) {
            throw AdminValidationException("村民车辆资料不完整")
        }
        profile.validate()
    } else {
        if (residentProfile != null) throw AdminValidationException("长期车辆不能保存村民资料")
        if (category == VehicleCategory.OTHER_LONG_TERM && longTermProfile?.organizationName.trimToNull() == null) {
            throw AdminValidationException("其他长期通行车辆必须填写单位名称")
        }
        longTermProfile?.validate()
    }
}

internal fun AdminUserCreateCommand.validate() {
    if (username.trim().length !in 3..64) throw AdminValidationException("账号名称长度应为3至64个字符")
    if (password.length < 6 || password.length > 128) throw AdminValidationException("密码长度应为6至128个字符")
}

internal fun AdminUserUpdateCommand.validate() {
    username?.let { if (it.trim().length !in 3..64) throw AdminValidationException("账号名称长度应为3至64个字符") }
    password?.let { if (it.length !in 6..128) throw AdminValidationException("密码长度应为6至128个字符") }
}

private fun AdminResidentProfile.validate() {
    if (ownerName.trim().length > 128 || identityCardNumber.trim().length > 32 || contactPhone.trimToNull()?.length ?: 0 > 32) {
        throw AdminValidationException("村民资料字段长度无效")
    }
}

private fun AdminLongTermProfile.validate() {
    if (organizationName.trimToNull()?.length ?: 0 > 255) {
        throw AdminValidationException("长期车辆资料字段长度无效")
    }
}

private fun String?.trimToNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)
private fun String.escapeLike(): String = replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
private fun Int.requireNonNegative(name: String) = also { if (it < 0) throw AdminValidationException("${name}无效") }
private fun Long.requirePositive(name: String) = also { if (it <= 0) throw AdminValidationException("${name}无效") }
private fun java.sql.Timestamp?.toIsoString(): String? = this?.toInstant()?.toString()

private val ALLOWED_ATTRIBUTE_KEYS = setOf(
    "vehicleUse",
    "passageArea",
    "position",
    "brandModel",
    "approvedCapacity",
    "plateColor",
)
