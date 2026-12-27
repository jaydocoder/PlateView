package com.jaydocoder.plateview.server.schedule

import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.infrastructure.database.AuditEvent
import com.jaydocoder.plateview.server.infrastructure.database.AuditLogWriterKey
import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.infrastructure.web.ApiErrorResponse
import com.jaydocoder.plateview.server.infrastructure.web.OPENAPI_SPEC_ID
import com.jaydocoder.plateview.server.infrastructure.web.requestContext
import com.jaydocoder.plateview.server.jooq.tables.ScheduleApplications.SCHEDULE_APPLICATIONS
import com.jaydocoder.plateview.server.jooq.tables.ScheduleConfiguration.SCHEDULE_CONFIGURATION
import com.jaydocoder.plateview.server.jooq.tables.ScheduleParticipants.SCHEDULE_PARTICIPANTS
import com.jaydocoder.plateview.server.jooq.tables.ScheduleShiftAssignments.SCHEDULE_SHIFT_ASSIGNMENTS
import com.jaydocoder.plateview.server.jooq.tables.ScheduleTemplateVersionParticipants.SCHEDULE_TEMPLATE_VERSION_PARTICIPANTS
import com.jaydocoder.plateview.server.jooq.tables.ScheduleTemplateVersions.SCHEDULE_TEMPLATE_VERSIONS
import com.jaydocoder.plateview.server.jooq.tables.ScheduleTemplates.SCHEDULE_TEMPLATES
import com.jaydocoder.plateview.server.jooq.tables.Users.USERS
import io.github.smiley4.ktorswaggerui.dsl.routing.delete as documentedDelete
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import io.github.smiley4.ktorswaggerui.dsl.routing.post as documentedPost
import io.github.smiley4.ktorswaggerui.dsl.routing.put as documentedPut
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.sql.Connection
import java.sql.SQLException
import java.time.Clock
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import javax.sql.DataSource
import kotlinx.serialization.Serializable
import org.jooq.impl.DSL

private val firstScheduleWeek = LocalDate.of(2026, 7, 27)
private val scheduleZone = ZoneId.of("Asia/Shanghai")

internal fun Application.configureScheduleFeature() {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return
    val service = ScheduleService(dataSource)
    routing {
        authenticate("access-token") {
            route("/schedule") {
                documentedGet("/week", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取周排班"
                    description = "按日期查询该周排班班次与人员"
                    tags = setOf("Schedule")
                    request { queryParameter<String>("date") { description = "周内任意日期，yyyy-MM-dd；缺省为今天" } }
                    response { code(HttpStatusCode.OK) { body<ScheduleWeekResponse>() } }
                }) {
                    val actorId = call.principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
                    val anchor = call.request.queryParameters["date"]?.let(::parseDate) ?: LocalDate.now()
                    call.respond(service.weekFor(actorId, anchor).toResponse())
                }
                documentedGet("/month", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取月排班"
                    description = "按月查询每天是否有排班"
                    tags = setOf("Schedule")
                    request { queryParameter<String>("month") { description = "月份，yyyy-MM；缺省为当月" } }
                    response { code(HttpStatusCode.OK) { body<ScheduleMonthResponse>() } }
                }) {
                    val actorId = call.principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
                    val month = call.request.queryParameters["month"]?.let(::parseMonth) ?: YearMonth.now()
                    call.respond(service.monthFor(actorId, month).toResponse())
                }
            }
            route("/admin/schedules") {
                documentedGet("/configuration", {
                    specId = OPENAPI_SPEC_ID
                    summary = "读取排班配置"
                    description = "读取轮回天数与排班参与人"
                    tags = setOf("Schedule")
                    response { code(HttpStatusCode.OK) { body<SchedulePlanningConfigurationResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator() ?: return@documentedGet
                    call.respond(service.configuration(actorId).toResponse())
                }
                documentedPut("/configuration", {
                    specId = OPENAPI_SPEC_ID
                    summary = "更新排班配置"
                    description = "更新轮回天数与排班参与人"
                    tags = setOf("Schedule")
                    request { body<ScheduleConfigurationRequest>() }
                    response { code(HttpStatusCode.OK) { body<SchedulePlanningConfigurationResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator() ?: return@documentedPut
                    val configuration = service.updateConfiguration(actorId, call.receive<ScheduleConfigurationRequest>().toCommand())
                    call.auditSchedule(actorId, "SCHEDULE_CONFIGURATION_UPDATE", actorId)
                    call.respond(configuration.toResponse())
                }
                documentedGet("/templates", {
                    specId = OPENAPI_SPEC_ID
                    summary = "查询排班模板列表"
                    tags = setOf("Schedule")
                    response { code(HttpStatusCode.OK) { body<TemplatesResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator() ?: return@documentedGet
                    call.respond(TemplatesResponse(service.templates(actorId).map(ScheduleTemplateSummary::toResponse)))
                }
                documentedPost("/templates", {
                    specId = OPENAPI_SPEC_ID
                    summary = "创建排班模板"
                    tags = setOf("Schedule")
                    request { body<ScheduleTemplateRequest>() }
                    response { code(HttpStatusCode.Created) { body<ScheduleTemplateResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator() ?: return@documentedPost
                    val template = service.createTemplate(actorId, call.receive<ScheduleTemplateRequest>().toCommand())
                    call.auditSchedule(actorId, "SCHEDULE_TEMPLATE_CREATE", template.id)
                    call.respond(HttpStatusCode.Created, template.toResponse())
                }
                documentedPut("/templates/{templateId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "更新排班模板"
                    tags = setOf("Schedule")
                    request {
                        pathParameter<String>("templateId") { description = "模板标识" }
                        body<ScheduleTemplateRequest>()
                    }
                    response { code(HttpStatusCode.OK) { body<ScheduleTemplateResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator() ?: return@documentedPut
                    val template = service.updateTemplate(call.templateId(), actorId, call.receive<ScheduleTemplateRequest>().toCommand())
                    call.auditSchedule(actorId, "SCHEDULE_TEMPLATE_UPDATE", template.id)
                    call.respond(template.toResponse())
                }
                documentedDelete("/templates/{templateId}", {
                    specId = OPENAPI_SPEC_ID
                    summary = "删除排班模板"
                    tags = setOf("Schedule")
                    request { pathParameter<String>("templateId") { description = "模板标识" } }
                    response { code(HttpStatusCode.NoContent) { description = "删除成功" } }
                }) {
                    val actorId = call.requirePrimaryAdministrator() ?: return@documentedDelete
                    service.deleteTemplate(call.templateId(), actorId)
                    call.auditSchedule(actorId, "SCHEDULE_TEMPLATE_DELETE", call.templateId())
                    call.respond(HttpStatusCode.NoContent)
                }
                documentedGet("/templates/{templateId}/preview", {
                    specId = OPENAPI_SPEC_ID
                    summary = "预览排班模板"
                    description = "按生效日期预览模板排班结果"
                    tags = setOf("Schedule")
                    request {
                        pathParameter<String>("templateId") { description = "模板标识" }
                        queryParameter<String>("effectiveFrom") { description = "生效日期，yyyy-MM-dd" }
                    }
                    response { code(HttpStatusCode.OK) { body<ScheduleWeekResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator() ?: return@documentedGet
                    val from = call.request.queryParameters["effectiveFrom"]?.let(::parseDate) ?: LocalDate.now()
                    call.respond(service.preview(call.templateId(), actorId, from).toResponse())
                }
                documentedPost("/applications", {
                    specId = OPENAPI_SPEC_ID
                    summary = "应用排班模板"
                    description = "把模板版本应用为生效排班"
                    tags = setOf("Schedule")
                    request { body<ScheduleApplicationRequest>() }
                    response { code(HttpStatusCode.Created) { body<ScheduleApplicationResponse>() } }
                }) {
                    val actorId = call.requirePrimaryAdministrator() ?: return@documentedPost
                    val request = call.receive<ScheduleApplicationRequest>()
                    val application = service.applyTemplate(request.templateId, parseDate(request.effectiveFrom), request.effectiveUntil?.let(::parseDate), actorId)
                    call.auditSchedule(actorId, "SCHEDULE_TEMPLATE_APPLY", application.id)
                    call.respond(HttpStatusCode.Created, application.toResponse())
                }
            }
        }
    }
}

private fun parseDate(value: String): LocalDate = try {
    LocalDate.parse(value)
} catch (_: Exception) {
    throw ScheduleValidationException("日期格式应为YYYY-MM-DD")
}

private fun parseMonth(value: String): YearMonth = try {
    YearMonth.parse(value)
} catch (_: Exception) {
    throw ScheduleValidationException("月份格式应为YYYY-MM")
}

private fun io.ktor.server.application.ApplicationCall.templateId(): Long = parameters["templateId"]?.toLongOrNull()
    ?.takeIf { it > 0 } ?: throw ScheduleValidationException("排班模板标识无效")

private suspend fun io.ktor.server.application.ApplicationCall.requirePrimaryAdministrator(): Long? {
    val actorId = principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
    val source = application.attributes[DataSourceKey]
    val authorization = AuthorizationService(source)
    if (authorization.canManageSchedule(actorId)) return actorId
    application.attributes.getOrNull(AuditLogWriterKey)?.write(AuditEvent(actorId, "SCHEDULE_ADMIN_ACCESS", "SCHEDULE", null, "DENIED", requestContext().requestId, kotlinx.serialization.json.JsonObject(emptyMap())))
    respond(HttpStatusCode.Forbidden, ApiErrorResponse("PRIMARY_ADMIN_REQUIRED", "没有排班管理权限", requestContext().requestId))
    return null
}

private fun io.ktor.server.application.ApplicationCall.auditSchedule(actorId: Long, action: String, targetId: Long) {
    application.attributes.getOrNull(AuditLogWriterKey)?.write(AuditEvent(actorId, action, "SCHEDULE_TEMPLATE", targetId, "SUCCESS", requestContext().requestId, kotlinx.serialization.json.JsonObject(emptyMap())))
}

private fun AuthorizationService.canManageSchedule(actorId: Long): Boolean =
    decision(actorId, PermissionCode.SCHEDULE_READ).source != com.jaydocoder.plateview.server.auth.GrantSource.USER_DENY &&
        hasPermission(actorId, PermissionCode.SCHEDULE_MANAGE)

internal class ScheduleService(
    private val dataSource: DataSource,
    private val clock: Clock = Clock.system(scheduleZone),
) {
    fun isScheduleEnabled(userId: Long): Boolean {
        val authorization = AuthorizationService(dataSource)
        return authorization.hasPermission(userId, PermissionCode.SCHEDULE_READ) || authorization.canManageSchedule(userId)
    }

    fun weekFor(actorId: Long, anchor: LocalDate): ScheduleWeek {
        val weekStart = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        dataSource.connection.use { connection ->
            if (AuthorizationService(dataSource).canManageSchedule(actorId)) return ScheduleWeek(weekStart, weekNumber(weekStart), emptyList())
            if (!AuthorizationService(dataSource).hasPermission(actorId, PermissionCode.SCHEDULE_READ) || !connection.isScheduleParticipant(actorId)) throw SchedulePermissionException("当前账号未加入排班")
        }
        return ScheduleWeek(weekStart, weekNumber(weekStart), (0L..6L).flatMap { offset -> dayAssignments(weekStart.plusDays(offset)) })
    }

    fun monthFor(actorId: Long, month: YearMonth): ScheduleMonth {
        dataSource.connection.use { connection ->
            if (AuthorizationService(dataSource).canManageSchedule(actorId)) {
                return ScheduleMonth(month, (1..month.lengthOfMonth()).map { day -> ScheduleMonthDay(month.atDay(day), false) })
            }
            if (!AuthorizationService(dataSource).hasPermission(actorId, PermissionCode.SCHEDULE_READ) || !connection.isScheduleParticipant(actorId)) throw SchedulePermissionException("当前账号未加入排班")
        }
        return ScheduleMonth(
            month,
            (1..month.lengthOfMonth()).map { day ->
                val date = month.atDay(day)
                ScheduleMonthDay(date, dayAssignments(date).any { shift -> shift.persons.any { person -> person.id == actorId } })
            },
        )
    }

    fun participants(actorId: Long): List<ScheduleParticipant> = dataSource.connection.use { connection ->
        connection.requirePrimary(actorId)
        JooqConfiguration.dsl(connection)
            .select(
                DSL.field("u.id", Long::class.java).`as`("id"),
                DSL.field("u.username", String::class.java).`as`("username"),
                DSL.field("u.real_name", String::class.java).`as`("real_name"),
                DSL.field("u.status", String::class.java).`as`("status"),
            )
            .from(SCHEDULE_PARTICIPANTS.`as`("p"))
            .join(USERS.`as`("u")).on(DSL.field("u.id").eq(DSL.field("p.account_id")))
            .where(DSL.field("p.enabled").eq(true))
            .and(DSL.field("u.status").eq("ACTIVE"))
            .orderBy(DSL.field("u.id"))
            .fetch()
            .map { it.toParticipant() }
    }

    fun configuration(actorId: Long): SchedulePlanningConfiguration = dataSource.connection.use { connection ->
        connection.requirePrimary(actorId)
        SchedulePlanningConfiguration(
            cycleDays = connection.configurationCycleDays(),
            participants = connection.enabledParticipants(),
            candidates = connection.scheduleCandidates(),
        )
    }

    fun updateConfiguration(actorId: Long, command: ScheduleConfigurationCommand): SchedulePlanningConfiguration = inTransaction { connection ->
        connection.requirePrimary(actorId)
        command.validate(connection)
        val dsl = JooqConfiguration.dsl(connection)
        dsl.update(SCHEDULE_CONFIGURATION)
            .set(DSL.field("cycle_days"), command.cycleDays)
            .set(DSL.field("updated_by"), actorId)
            .set(DSL.field("updated_at"), DSL.currentTimestamp())
            .where(DSL.field("id").eq(1)).execute()
        dsl.update(SCHEDULE_PARTICIPANTS)
            .set(DSL.field("enabled"), false)
            .where(DSL.field("enabled").eq(true))
            .execute()
        if (command.participantIds.isNotEmpty()) {
            dsl.update(SCHEDULE_PARTICIPANTS)
                .set(DSL.field("enabled"), true)
                .where(DSL.field("account_id").`in`(command.participantIds))
                .execute()
        }
        command.participantIds.forEach { participantId ->
            dsl.insertInto(SCHEDULE_PARTICIPANTS)
                .columns(DSL.field("account_id"), DSL.field("enabled"))
                .values(participantId, true)
                .onConflict(DSL.field("account_id"))
                .doUpdate()
                .set(DSL.field("enabled"), true)
                .execute()
        }
        SchedulePlanningConfiguration(command.cycleDays, connection.enabledParticipants(), connection.scheduleCandidates())
    }

    fun templates(actorId: Long): List<ScheduleTemplateSummary> = dataSource.connection.use { connection ->
        connection.requirePrimary(actorId)
        val currentDate = scheduleCurrentDate(clock)
        val dsl = JooqConfiguration.dsl(connection)
        val template = SCHEDULE_TEMPLATES.`as`("t")
        val version = SCHEDULE_TEMPLATE_VERSIONS.`as`("v")
        val participant = SCHEDULE_TEMPLATE_VERSION_PARTICIPANTS.`as`("p")
        val application = SCHEDULE_APPLICATIONS.`as`("a")
        val appliedVersion = SCHEDULE_TEMPLATE_VERSIONS.`as`("applied_version")
        val latestVersionNumber = DSL.select(DSL.max(DSL.field("v2.version_number", Int::class.java)))
            .from(SCHEDULE_TEMPLATE_VERSIONS.`as`("v2"))
            .where(DSL.field("v2.template_id", Long::class.java).eq(DSL.field("t.id", Long::class.java)))
        val participantIdsText = DSL.field(
            "COALESCE((SELECT string_agg({0}.account_id::TEXT, ',' ORDER BY {0}.account_id) FROM schedule_template_version_participants {0} WHERE {0}.template_version_id = {1}.id), '')",
            String::class.java,
            DSL.name("p"),
            DSL.name("v"),
        ).`as`("participant_ids_text")
        val effectiveFrom = DSL.select(DSL.max(DSL.field("a.effective_from", java.time.LocalDate::class.java)))
            .from(application)
            .join(appliedVersion).on(DSL.field("applied_version.id", Long::class.java).eq(DSL.field("a.template_version_id", Long::class.java)))
            .where(DSL.field("applied_version.template_id", Long::class.java).eq(DSL.field("t.id", Long::class.java)))
            .asField<java.time.LocalDate>("effective_from")
        val effectiveUntil = DSL.select(DSL.max(DSL.field("a.effective_until", java.time.LocalDate::class.java)))
            .from(application)
            .join(appliedVersion).on(DSL.field("applied_version.id", Long::class.java).eq(DSL.field("a.template_version_id", Long::class.java)))
            .where(DSL.field("applied_version.template_id", Long::class.java).eq(DSL.field("t.id", Long::class.java)))
            .asField<java.time.LocalDate>("effective_until")
        val activeTemplateId = DSL.select(DSL.field("applied_version.template_id", Long::class.java))
            .from(application)
            .join(appliedVersion).on(DSL.field("applied_version.id", Long::class.java).eq(DSL.field("a.template_version_id", Long::class.java)))
            .where(DSL.field("a.effective_from", java.time.LocalDate::class.java).le(currentDate))
            .and(
                DSL.field("a.effective_until", java.time.LocalDate::class.java).isNull
                    .or(DSL.field("a.effective_until", java.time.LocalDate::class.java).ge(currentDate)),
            )
            .orderBy(DSL.field("a.effective_from").desc())
            .limit(1)
        val status = org.jooq.impl.DSL.`when`(DSL.field("t.id", Long::class.java).eq(activeTemplateId), DSL.inline("ACTIVE")).otherwise(DSL.inline("INACTIVE"))
        return dsl.select(
                DSL.field("t.id", Long::class.java).`as`("id"),
                DSL.field("t.name", String::class.java).`as`("name"),
                DSL.field("v.id", Long::class.java).`as`("version_id"),
                DSL.field("v.version_number", Int::class.java).`as`("version_number"),
                DSL.field("v.cycle_days", Int::class.java).`as`("cycle_days"),
                participantIdsText,
                effectiveFrom,
                effectiveUntil,
                status.`as`("status"),
            )
            .from(template)
            .join(version).on(DSL.field("v.template_id", Long::class.java).eq(DSL.field("t.id", Long::class.java)))
            .where(DSL.field("t.archived_at", java.sql.Timestamp::class.java).isNull())
            .and(DSL.field("v.version_number", Int::class.java).eq(latestVersionNumber))
            .orderBy(DSL.field("t.updated_at").desc(), DSL.field("t.id").desc())
            .fetch()
            .map { it.toTemplateSummary() }
    }

    fun createTemplate(actorId: Long, command: ScheduleTemplateCommand): ScheduleTemplateSummary = inTransaction { connection ->
        connection.requirePrimary(actorId)
        command.validate(connection)
        val templateId = JooqConfiguration.dsl(connection).insertInto(SCHEDULE_TEMPLATES)
            .columns(DSL.field("name"), DSL.field("created_by"))
            .values(command.name.trim(), actorId).returning(DSL.field("id")).fetchOne(0, Long::class.java)
            ?: error("创建排班模板后未返回标识")
        val versionId = insertVersion(connection, templateId, 1, actorId, command)
        ScheduleTemplateSummary(templateId, command.name.trim(), versionId, 1, command.cycleDays, command.participantIds, null, null, "INACTIVE")
    }

    fun updateTemplate(templateId: Long, actorId: Long, command: ScheduleTemplateCommand): ScheduleTemplateSummary = inTransaction { connection ->
        connection.requirePrimary(actorId)
        command.validate(connection)
        val nextVersion = JooqConfiguration.dsl(connection).select(
            DSL.coalesce(DSL.max(DSL.field("version_number", Int::class.java)), DSL.inline(0)).add(1),
        ).from(SCHEDULE_TEMPLATE_VERSIONS).where(DSL.field("template_id").eq(templateId))
            .fetchOne(0, Int::class.java) ?: 1
        val updated = JooqConfiguration.dsl(connection).update(SCHEDULE_TEMPLATES)
            .set(DSL.field("name"), command.name.trim())
            .where(DSL.field("id").eq(templateId))
            .and(DSL.field("archived_at").isNull()).execute()
        if (updated == 0) throw ScheduleNotFoundException("排班模板不存在")
        val versionId = insertVersion(connection, templateId, nextVersion, actorId, command)
        ScheduleTemplateSummary(templateId, command.name.trim(), versionId, nextVersion, command.cycleDays, command.participantIds, null, null, "INACTIVE")
    }

    fun deleteTemplate(templateId: Long, actorId: Long) = inTransaction { connection ->
        connection.requirePrimary(actorId)
        val used = JooqConfiguration.dsl(connection)
            .selectOne()
            .from(SCHEDULE_APPLICATIONS.`as`("a"))
            .join(SCHEDULE_TEMPLATE_VERSIONS.`as`("v")).on(DSL.field("v.id").eq(DSL.field("a.template_version_id")))
            .where(DSL.field("v.template_id", Long::class.java).eq(templateId))
            .fetchOne() != null
        if (used) throw ScheduleValidationException("已应用的模板不能删除，请保留历史版本")
        val changed = JooqConfiguration.dsl(connection).deleteFrom(SCHEDULE_TEMPLATES)
            .where(DSL.field("id").eq(templateId)).execute()
        if (changed == 0) throw ScheduleNotFoundException("排班模板不存在")
    }

    fun applyTemplate(templateId: Long, effectiveFrom: LocalDate, effectiveUntil: LocalDate?, actorId: Long): ScheduleApplication = inTransaction { connection ->
        connection.requirePrimary(actorId)
        require(effectiveUntil == null || !effectiveUntil.isBefore(effectiveFrom)) { "结束日期不能早于开始日期" }
        val version = latestVersion(connection, templateId) ?: throw ScheduleNotFoundException("排班模板不存在")
        val id = JooqConfiguration.dsl(connection)
            .insertInto(SCHEDULE_APPLICATIONS)
            .columns(
                DSL.field("template_version_id"), DSL.field("effective_from"),
                DSL.field("effective_until"), DSL.field("applied_by"),
            )
            .values(version.id, effectiveFrom, effectiveUntil, actorId)
            .onConflict(DSL.field("effective_from"))
            .doUpdate()
            .set(DSL.field("template_version_id", Long::class.java), DSL.field("excluded.template_version_id", Long::class.java))
            .set(DSL.field("effective_until", java.time.LocalDate::class.java), DSL.field("excluded.effective_until", java.time.LocalDate::class.java))
            .set(DSL.field("applied_by", Long::class.java), DSL.field("excluded.applied_by", Long::class.java))
            .set(DSL.field("applied_at", java.sql.Timestamp::class.java), DSL.currentTimestamp())
            .returning(DSL.field("id"))
            .fetchOne(0, Long::class.java)!!
        connection.replaceEnabledScheduleParticipants(version.id)
        ScheduleApplication(id, templateId, version.versionNumber, effectiveFrom, effectiveUntil)
    }

    fun preview(templateId: Long, actorId: Long, effectiveFrom: LocalDate): ScheduleWeek {
        dataSource.connection.use { connection ->
            connection.requirePrimary(actorId)
            val version = latestVersion(connection, templateId) ?: throw ScheduleNotFoundException("排班模板不存在")
            val values = (0 until version.cycleDays).flatMap { offset -> assignmentsForVersion(connection, version.id, offset + 1, effectiveFrom.plusDays(offset.toLong())) }
            return ScheduleWeek(effectiveFrom, 0, values)
        }
    }

    private fun dayAssignments(date: LocalDate): List<ScheduleShift> = dataSource.connection.use { connection ->
        val applicationRow = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("a.effective_from", java.time.LocalDate::class.java),
                DSL.field("a.effective_until", java.time.LocalDate::class.java),
                DSL.field("v.id", Long::class.java).`as`("id"),
                DSL.field("v.cycle_days", Int::class.java).`as`("cycle_days"),
            )
            .from(SCHEDULE_APPLICATIONS.`as`("a"))
            .join(SCHEDULE_TEMPLATE_VERSIONS.`as`("v")).on(DSL.field("v.id").eq(DSL.field("a.template_version_id")))
            .where(DSL.field("a.effective_from", java.time.LocalDate::class.java).le(date))
            .orderBy(DSL.field("a.effective_from").desc())
            .limit(1)
            .fetchOne() ?: return emptyList()
        val from = applicationRow.get("effective_from", LocalDate::class.java)!!
        val until = applicationRow.get("effective_until", LocalDate::class.java)
        if (until != null && date.isAfter(until)) return emptyList()
        val application = ScheduleApplicationResolution(from, until, applicationRow.get("id", Long::class.java)!!, applicationRow.get("cycle_days", Int::class.java)!!)
        val cycleDay = scheduleCycleDay(application.effectiveFrom, date, application.cycleDays)
        return assignmentsForVersion(connection, application.versionId, cycleDay, date)
    }

    private fun assignmentsForVersion(connection: Connection, versionId: Long, cycleDay: Int, date: LocalDate): List<ScheduleShift> {
        val rows = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("a.shift_type", String::class.java),
                DSL.field("u.id", Long::class.java).`as`("id"),
                DSL.field("u.username", String::class.java).`as`("username"),
                DSL.field("u.real_name", String::class.java).`as`("real_name"),
            )
            .from(SCHEDULE_SHIFT_ASSIGNMENTS.`as`("a"))
            .join(USERS.`as`("u")).on(DSL.field("u.id").eq(DSL.field("a.account_id")))
            .where(DSL.field("a.template_version_id", Long::class.java).eq(versionId))
            .and(DSL.field("a.cycle_day", Int::class.java).eq(cycleDay))
            .orderBy(DSL.field("a.shift_type"), DSL.field("a.display_order"), DSL.field("u.id"))
            .fetch()
        val names = linkedMapOf<ShiftType, MutableList<SchedulePerson>>()
        rows.forEach { row ->
            names.getOrPut(ShiftType.valueOf(row.get("shift_type", String::class.java)!!)) { mutableListOf() }.add(row.toPerson())
        }
        return ShiftType.entries.mapNotNull { type -> names[type]?.let { ScheduleShift(date, type, it) } }
    }

    private fun insertVersion(connection: Connection, templateId: Long, versionNumber: Int, actorId: Long, command: ScheduleTemplateCommand): Long {
        connection.enableScheduleParticipants(command.participantIds)
        val versionId = JooqConfiguration.dsl(connection).insertInto(SCHEDULE_TEMPLATE_VERSIONS)
            .set(DSL.field("template_id", Long::class.java), templateId)
            .set(DSL.field("version_number", Int::class.java), versionNumber)
            .set(DSL.field("cycle_days", Int::class.java), command.cycleDays)
            .set(DSL.field("created_by", Long::class.java), actorId)
            .returning(DSL.field("id")).fetchOne(0, Long::class.java)!!
        command.participantIds.forEach { participantId ->
            JooqConfiguration.dsl(connection)
                .insertInto(SCHEDULE_TEMPLATE_VERSION_PARTICIPANTS)
                .columns(DSL.field("template_version_id"), DSL.field("account_id"))
                .values(versionId, participantId)
                .execute()
        }
        command.assignments.forEach { assignment -> assignment.accountIds.forEachIndexed { index, accountId ->
            JooqConfiguration.dsl(connection)
                .insertInto(SCHEDULE_SHIFT_ASSIGNMENTS)
                .columns(
                    DSL.field("template_version_id"), DSL.field("cycle_day"),
                    DSL.field("shift_type"), DSL.field("account_id"), DSL.field("display_order"),
                )
                .values(versionId, assignment.cycleDay, assignment.shiftType.name, accountId, index + 1)
                .execute()
        } }
        return versionId
    }

    private fun latestVersion(connection: Connection, templateId: Long): TemplateVersion? =
        JooqConfiguration.dsl(connection).select(
                DSL.field("v.id", Long::class.java),
                DSL.field("v.version_number", Int::class.java),
                DSL.field("v.cycle_days", Int::class.java),
            )
            .from(SCHEDULE_TEMPLATES.`as`("t"))
            .join(SCHEDULE_TEMPLATE_VERSIONS.`as`("v"))
            .on(DSL.field("v.template_id", Long::class.java).eq(DSL.field("t.id", Long::class.java)))
            .where(DSL.field("t.id", Long::class.java).eq(templateId))
            .and(DSL.field("t.archived_at", java.sql.Timestamp::class.java).isNull())
            .orderBy(DSL.field("v.version_number").desc())
            .limit(1)
            .fetchOne()
            ?.let { TemplateVersion(it.get(0, Long::class.java)!!, it.get(1, Int::class.java)!!, it.get(2, Int::class.java)!!) }

    private fun ScheduleConfigurationCommand.validate(connection: Connection) {
        if (cycleDays !in 1..15) throw ScheduleValidationException("循环天数应为1至15天")
        if (participantIds.isEmpty() || participantIds.size != participantIds.distinct().size) throw ScheduleValidationException("请至少选择一名不重复的排班成员")
        val candidateIds = connection.scheduleCandidates().mapTo(mutableSetOf()) { it.id }
        if (participantIds.any { it !in candidateIds }) throw ScheduleValidationException("排班成员必须是具有真实姓名的有效账号")
    }

    private fun ScheduleTemplateCommand.validate(connection: Connection) {
        if (name.trim().length !in 1..64) throw ScheduleValidationException("模板名称长度应为1至64个字符")
        if (cycleDays !in 1..15) throw ScheduleValidationException("循环天数应为1至15天")
        if (participantIds.isEmpty() || participantIds.size != participantIds.distinct().size) throw ScheduleValidationException("请至少选择一名不重复的排班成员")
        val candidateIds = connection.scheduleCandidates().mapTo(mutableSetOf()) { it.id }
        if (participantIds.any { it !in candidateIds }) throw ScheduleValidationException("排班成员必须是具有真实姓名的有效账号")
        val expected = (1..cycleDays).flatMap { day -> ShiftType.entries.map { type -> day to type } }.toSet()
        val actual = assignments.map { it.cycleDay to it.shiftType }.toSet()
        if (actual != expected || assignments.size != expected.size) throw ScheduleValidationException("每一天必须完整配置四类班次")
        assignments.forEach { assignment ->
            if (assignment.accountIds.size !in 1..3 || assignment.accountIds.distinct().size != assignment.accountIds.size) throw ScheduleValidationException("每个班次应选择1至3名不重复人员")
            if (assignment.cycleDay !in 1..cycleDays) throw ScheduleValidationException("班次日期超出轮回范围")
        }
        if (assignments.flatMap { it.accountIds }.any { it !in participantIds }) throw ScheduleValidationException("班次人员必须来自本模板的排班成员")
    }

    private fun Connection.requirePrimary(actorId: Long) { if (!AuthorizationService(dataSource).canManageSchedule(actorId)) throw SchedulePermissionException("没有排班管理权限") }
    private fun Connection.configurationCycleDays(): Int =
        JooqConfiguration.dsl(this).select(DSL.field("cycle_days", Int::class.java))
            .from(SCHEDULE_CONFIGURATION)
            .where(DSL.field("id").eq(1))
            .fetchOne(0, Int::class.java) ?: 9
    private fun Connection.enabledParticipants(): List<ScheduleParticipant> =
        JooqConfiguration.dsl(this)
            .select(
                DSL.field("u.id", Long::class.java).`as`("id"),
                DSL.field("u.username", String::class.java).`as`("username"),
                DSL.field("u.real_name", String::class.java).`as`("real_name"),
                DSL.field("u.status", String::class.java).`as`("status"),
            )
            .from(SCHEDULE_PARTICIPANTS.`as`("p"))
            .join(USERS.`as`("u")).on(DSL.field("u.id").eq(DSL.field("p.account_id")))
            .where(DSL.field("p.enabled").eq(true).and(DSL.field("u.status").eq("ACTIVE")))
            .orderBy(DSL.field("u.real_name"), DSL.field("u.username"))
            .fetch()
            .map { it.toParticipant() }
    private fun Connection.enableScheduleParticipants(participantIds: List<Long>) {
        participantIds.forEach { participantId ->
            JooqConfiguration.dsl(this)
                .insertInto(SCHEDULE_PARTICIPANTS)
                .columns(DSL.field("account_id"), DSL.field("enabled"))
                .values(participantId, true)
                .onConflict(DSL.field("account_id"))
                .doUpdate()
                .set(DSL.field("enabled"), true)
                .execute()
        }
    }
    private fun Connection.replaceEnabledScheduleParticipants(versionId: Long) {
        val exists = DSL.selectOne()
            .from(SCHEDULE_TEMPLATE_VERSION_PARTICIPANTS.`as`("v"))
            .where(DSL.field("v.template_version_id").eq(versionId))
            .and(DSL.field("v.account_id").eq(DSL.field("p.account_id")))
        JooqConfiguration.dsl(this)
            .update(SCHEDULE_PARTICIPANTS.`as`("p"))
            .set(DSL.field("enabled", Boolean::class.java), DSL.exists(exists))
            .execute()
    }
    private fun Connection.scheduleCandidates(): List<ScheduleParticipant> =
        JooqConfiguration.dsl(this)
            .select(
                DSL.field("u.id", Long::class.java).`as`("id"),
                DSL.field("u.username", String::class.java).`as`("username"),
                DSL.field("u.real_name", String::class.java).`as`("real_name"),
                DSL.field("u.status", String::class.java).`as`("status"),
            )
            .from(USERS.`as`("u"))
            .where(DSL.field("u.status").eq("ACTIVE"))
            .and(DSL.field("NULLIF(BTRIM(u.real_name), '')").isNotNull)
            .orderBy(DSL.field("u.real_name"), DSL.field("u.username"))
            .fetch()
            .map { it.toParticipant() }
    private fun Connection.isScheduleParticipant(userId: Long): Boolean =
        JooqConfiguration.dsl(this).selectOne()
            .from(SCHEDULE_PARTICIPANTS.`as`("p"))
            .join(USERS.`as`("u")).on(DSL.field("u.id").eq(DSL.field("p.account_id")))
            .where(DSL.field("p.account_id").eq(userId))
            .and(DSL.field("p.enabled").eq(true))
            .and(DSL.field("u.status").eq("ACTIVE"))
            .fetchOne() != null
    private fun org.jooq.Record.toParticipant() = ScheduleParticipant(
        get("id", Long::class.java)!!, get("username", String::class.java)!!,
        get("real_name", String::class.java) ?: get("username", String::class.java)!!, get("status", String::class.java)!!,
    )
    private fun org.jooq.Record.toPerson() = SchedulePerson(
        get("id", Long::class.java)!!, get("username", String::class.java)!!,
        get("real_name", String::class.java) ?: get("username", String::class.java)!!,
    )
    private fun org.jooq.Record.toTemplateSummary(): ScheduleTemplateSummary {
        val rawParticipants = get("participant_ids_text") ?: get("participant_ids")
        val participants = when (rawParticipants) {
            null -> emptyList()
            is java.sql.Array -> when (val values = rawParticipants.array) {
                is LongArray -> values.toList()
                is Array<*> -> values.mapNotNull { (it as? Number)?.toLong() }
                else -> emptyList()
            }
            is Array<*> -> rawParticipants.mapNotNull { (it as? Number)?.toLong() }
            is Collection<*> -> rawParticipants.mapNotNull { (it as? Number)?.toLong() }
            else -> rawParticipants.toString().trim('[', ']').split(',').mapNotNull { it.trim().toLongOrNull() }
        }
        return ScheduleTemplateSummary(
            get("id", Long::class.java)!!,
            get("name", String::class.java)!!,
            get("version_id", Long::class.java)!!,
            get("version_number", Int::class.java)!!,
            get("cycle_days", Int::class.java)!!,
            participants,
            get("effective_from", LocalDate::class.java),
            get("effective_until", LocalDate::class.java),
            get("status", String::class.java)!!,
        )
    }
    private fun <T> inTransaction(block: (Connection) -> T): T = JooqConfiguration.transaction(dataSource, block)
}

private fun weekNumber(weekStart: LocalDate): Int = ChronoUnit.WEEKS.between(firstScheduleWeek, weekStart).toInt() + 1
internal fun scheduleCycleDay(effectiveFrom: LocalDate, date: LocalDate, cycleDays: Int): Int {
    require(cycleDays in 1..15) { "轮回天数应为1至15天" }
    require(!date.isBefore(effectiveFrom)) { "排班日期不能早于模板生效日期" }
    return ((ChronoUnit.DAYS.between(effectiveFrom, date) % cycleDays) + 1).toInt()
}

internal fun scheduleCurrentDate(clock: Clock): LocalDate = LocalDate.now(clock.withZone(scheduleZone))
private data class ScheduleApplicationResolution(val effectiveFrom: LocalDate, val effectiveUntil: LocalDate?, val versionId: Long, val cycleDays: Int)
private data class TemplateVersion(val id: Long, val versionNumber: Int, val cycleDays: Int)
internal enum class ShiftType { MORNING, AFTERNOON, SMALL_NIGHT, NIGHT }
internal data class SchedulePerson(val id: Long, val username: String, val realName: String)
internal data class ScheduleParticipant(val id: Long, val username: String, val realName: String, val status: String)
internal data class SchedulePlanningConfiguration(val cycleDays: Int, val participants: List<ScheduleParticipant>, val candidates: List<ScheduleParticipant>)
internal data class ScheduleShift(val date: LocalDate, val shiftType: ShiftType, val persons: List<SchedulePerson>)
internal data class ScheduleWeek(val weekStart: LocalDate, val weekNumber: Int, val shifts: List<ScheduleShift>)
internal data class ScheduleMonthDay(val date: LocalDate, val hasShift: Boolean)
internal data class ScheduleMonth(val month: YearMonth, val days: List<ScheduleMonthDay>)
internal data class ScheduleTemplateSummary(
    val id: Long,
    val name: String,
    val versionId: Long,
    val versionNumber: Int,
    val cycleDays: Int,
    val participantIds: List<Long>,
    val effectiveFrom: LocalDate?,
    val effectiveUntil: LocalDate?,
    val status: String,
)
internal data class ScheduleApplication(val id: Long, val templateId: Long, val versionNumber: Int, val effectiveFrom: LocalDate, val effectiveUntil: LocalDate?)
internal data class ScheduleConfigurationCommand(val cycleDays: Int, val participantIds: List<Long>)
internal data class ScheduleTemplateCommand(
    val name: String,
    val cycleDays: Int,
    val participantIds: List<Long>,
    val assignments: List<ScheduleAssignmentCommand>,
)
internal data class ScheduleAssignmentCommand(val cycleDay: Int, val shiftType: ShiftType, val accountIds: List<Long>)
internal class ScheduleValidationException(message: String) : IllegalArgumentException(message)
internal class SchedulePermissionException(message: String) : IllegalStateException(message)
internal class ScheduleNotFoundException(message: String) : NoSuchElementException(message)

@Serializable private data class ScheduleConfigurationRequest(val cycleDays: Int, val participantIds: List<Long>) {
    fun toCommand() = ScheduleConfigurationCommand(cycleDays, participantIds)
}
@Serializable private data class ScheduleTemplateRequest(
    val name: String,
    val cycleDays: Int,
    val participantIds: List<Long>,
    val assignments: List<ScheduleAssignmentRequest>,
) {
    fun toCommand() = ScheduleTemplateCommand(name, cycleDays, participantIds, assignments.map { ScheduleAssignmentCommand(it.cycleDay, try { ShiftType.valueOf(it.shiftType) } catch (_: Exception) { throw ScheduleValidationException("班次类型无效") }, it.accountIds) })
}
@Serializable private data class ScheduleAssignmentRequest(val cycleDay: Int, val shiftType: String, val accountIds: List<Long>)
@Serializable private data class ScheduleApplicationRequest(val templateId: Long, val effectiveFrom: String, val effectiveUntil: String? = null)
@Serializable private data class ParticipantsResponse(val items: List<ScheduleParticipantResponse>)
@Serializable private data class ScheduleParticipantResponse(val id: Long, val username: String, val realName: String, val status: String)
@Serializable private data class SchedulePlanningConfigurationResponse(val cycleDays: Int, val participants: List<ScheduleParticipantResponse>, val candidates: List<ScheduleParticipantResponse>)
@Serializable private data class TemplatesResponse(val items: List<ScheduleTemplateResponse>)
@Serializable private data class ScheduleTemplateResponse(
    val id: Long,
    val name: String,
    val versionId: Long,
    val versionNumber: Int,
    val cycleDays: Int,
    val participantIds: List<Long>,
    val effectiveFrom: String?,
    val effectiveUntil: String?,
    val status: String,
)
@Serializable private data class ScheduleWeekResponse(val weekStart: String, val weekNumber: Int, val shifts: List<ScheduleShiftResponse>)
@Serializable private data class ScheduleMonthResponse(val month: String, val days: List<ScheduleMonthDayResponse>)
@Serializable private data class ScheduleMonthDayResponse(val date: String, val hasShift: Boolean)
@Serializable private data class ScheduleShiftResponse(val date: String, val shiftType: String, val persons: List<SchedulePersonResponse>)
@Serializable private data class SchedulePersonResponse(val id: Long, val username: String, val realName: String)
@Serializable private data class ScheduleApplicationResponse(val id: Long, val templateId: Long, val versionNumber: Int, val effectiveFrom: String, val effectiveUntil: String?)
private fun ScheduleParticipant.toResponse() = ScheduleParticipantResponse(id, username, realName, status)
private fun SchedulePlanningConfiguration.toResponse() = SchedulePlanningConfigurationResponse(cycleDays, participants.map { it.toResponse() }, candidates.map { it.toResponse() })
private fun ScheduleTemplateSummary.toResponse() = ScheduleTemplateResponse(id, name, versionId, versionNumber, cycleDays, participantIds, effectiveFrom?.toString(), effectiveUntil?.toString(), status)
private fun ScheduleWeek.toResponse() = ScheduleWeekResponse(weekStart.toString(), weekNumber, shifts.map { it.toResponse() })
private fun ScheduleMonth.toResponse() = ScheduleMonthResponse(month.toString(), days.map { ScheduleMonthDayResponse(it.date.toString(), it.hasShift) })
private fun ScheduleShift.toResponse() = ScheduleShiftResponse(date.toString(), shiftType.name, persons.map { SchedulePersonResponse(it.id, it.username, it.realName) })
private fun ScheduleApplication.toResponse() = ScheduleApplicationResponse(id, templateId, versionNumber, effectiveFrom.toString(), effectiveUntil?.toString())
