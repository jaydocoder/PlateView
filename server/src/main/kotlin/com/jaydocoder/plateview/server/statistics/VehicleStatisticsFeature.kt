package com.jaydocoder.plateview.server.statistics

import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.infrastructure.database.DataSourceKey
import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.infrastructure.web.OPENAPI_SPEC_ID
import com.jaydocoder.plateview.server.jooq.tables.VehicleQueryEvents.VEHICLE_QUERY_EVENTS
import com.jaydocoder.plateview.server.jooq.tables.Vehicles.VEHICLES
import io.github.smiley4.ktorswaggerui.dsl.routing.get as documentedGet
import io.github.smiley4.ktorswaggerui.dsl.routing.post as documentedPost
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.sql.Timestamp
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource
import kotlinx.serialization.Serializable
import org.jooq.impl.DSL

internal fun Application.configureVehicleStatisticsFeature() {
    val dataSource = attributes.getOrNull(DataSourceKey) ?: return
    val service = VehicleStatisticsService(dataSource)
    routing {
        authenticate("access-token") {
            route("/statistics") {
                documentedGet({
                    specId = OPENAPI_SPEC_ID
                    summary = "查询车辆统计概览"
                    description = "返回汇总、趋势、分类与热门车牌统计"
                    tags = setOf("VehicleStatistics")
                    request {
                        queryParameter<String>("range") { description = "统计范围：TODAY/SEVEN_DAYS/THIRTY_DAYS/ALL_TIME" }
                        queryParameter<String>("category") { description = "车辆类别筛选" }
                        queryParameter<String>("scope") { description = "统计范围：ME/ALL（ALL 需 statistics.read_all）" }
                    }
                    response { code(HttpStatusCode.OK) { body<StatisticsResponse>() } }
                }) {
                    val principal = call.principal<JWTPrincipal>()!!
                    val actorId = principal.payload.getClaim("userId").asLong()
                        ?: throw IllegalArgumentException("登录状态无效")
                    val authorization = AuthorizationService(dataSource)
                    val isPrimaryAdministrator = authorization.hasPermission(actorId, PermissionCode.STATISTICS_READ_ALL)
                    val filter = StatisticsFilter.fromRequest(
                        range = call.request.queryParameters["range"],
                        category = call.request.queryParameters["category"],
                        scope = call.request.queryParameters["scope"],
                        actorId = actorId,
                        isPrimaryAdministrator = isPrimaryAdministrator,
                    )
                    call.respond(service.query(filter))
                }
                documentedGet("/events", {
                    specId = OPENAPI_SPEC_ID
                    summary = "查询车辆查询事件历史"
                    description = "分页返回查询事件历史，支持按车牌关键词过滤"
                    tags = setOf("VehicleStatistics")
                    request {
                        queryParameter<String>("range") { description = "统计范围" }
                        queryParameter<String>("category") { description = "车辆类别筛选" }
                        queryParameter<String>("scope") { description = "统计范围：ME/ALL" }
                        queryParameter<String>("query") { description = "车牌关键词" }
                        queryParameter<String>("limit") { description = "分页大小，1-50" }
                        queryParameter<String>("offset") { description = "分页偏移" }
                    }
                    response { code(HttpStatusCode.OK) { body<StatisticsHistoryResponse>() } }
                }) {
                    val principal = call.principal<JWTPrincipal>()!!
                    val actorId = principal.payload.getClaim("userId").asLong()
                        ?: throw IllegalArgumentException("登录状态无效")
                    val authorization = AuthorizationService(dataSource)
                    val isPrimaryAdministrator = authorization.hasPermission(actorId, PermissionCode.STATISTICS_READ_ALL)
                    val filter = StatisticsFilter.fromRequest(
                        range = call.request.queryParameters["range"],
                        category = call.request.queryParameters["category"],
                        scope = call.request.queryParameters["scope"],
                        actorId = actorId,
                        isPrimaryAdministrator = isPrimaryAdministrator,
                    )
                    val page = StatisticsHistoryPage.fromRequest(
                        query = call.request.queryParameters["query"],
                        limit = call.request.queryParameters["limit"],
                        offset = call.request.queryParameters["offset"],
                    )
                    call.respond(service.queryHistory(filter, page))
                }
                documentedPost("/events", {
                    specId = OPENAPI_SPEC_ID
                    summary = "同步车辆查询事件"
                    description = "上报客户端记录的车辆查询事件（幂等，按 eventId 去重）"
                    tags = setOf("VehicleStatistics")
                    request { body<QueryEventSyncRequest>() }
                    response { code(HttpStatusCode.OK) { body<QueryEventSyncResponse>() } }
                }) {
                    val actorId = call.principal<JWTPrincipal>()!!.payload.getClaim("userId").asLong()
                        ?: throw IllegalArgumentException("登录状态无效")
                    val request = call.receive<QueryEventSyncRequest>()
                    call.respond(QueryEventSyncResponse(service.synchronize(actorId, request.events)))
                }
            }
        }
    }
}

internal class VehicleStatisticsService(private val dataSource: DataSource) {
    fun query(filter: StatisticsFilter): StatisticsResponse = dataSource.connection.use { connection ->
        val dsl = JooqConfiguration.dsl(connection)
        val events = VEHICLE_QUERY_EVENTS
        val summaryRow = dsl.select(
                DSL.count().`as`("total"),
                DSL.countDistinct(DSL.field("vehicle_id")).`as`("plates"),
                DSL.countDistinct(DSL.field("actor_id")).`as`("actors"),
            )
            .from(events)
            .where(filter.toCondition())
            .fetchOne()!!
        val summary = StatisticsSummary(
            summaryRow.get("total", Long::class.java) ?: 0L,
            summaryRow.get("plates", Long::class.java) ?: 0L,
            summaryRow.get("actors", Long::class.java) ?: 0L,
        )
        val bucketExpression = if (filter.range == StatisticsRange.TODAY) {
            "TO_CHAR(queried_at AT TIME ZONE 'Asia/Shanghai', 'HH24:00')"
        } else {
            "TO_CHAR(queried_at AT TIME ZONE 'Asia/Shanghai', 'MM-DD')"
        }
        val bucketField = DSL.field(bucketExpression, String::class.java)
        val trend = dsl.select(bucketField.`as`("bucket"), DSL.count().`as`("total"))
            .from(events)
            .where(filter.toCondition())
            .groupBy(bucketField)
            .orderBy(bucketField)
            .fetch()
            .map { StatisticsTrendPoint(it.get("bucket", String::class.java)!!, it.get("total", Long::class.java) ?: 0L) }
        val categoryField = DSL.field("category", String::class.java)
        val categories = dsl.select(categoryField, DSL.count().`as`("total"))
            .from(events)
            .where(filter.toCondition())
            .groupBy(categoryField)
            .orderBy(DSL.field("total").desc(), categoryField)
            .fetch()
            .map { StatisticsCategoryPoint(it.get("category", String::class.java)!!, it.get("total", Long::class.java) ?: 0L) }
        val event = VEHICLE_QUERY_EVENTS.`as`("event")
        val vehicle = VEHICLES.`as`("vehicle")
        val topPlates = dsl.select(
                DSL.field("vehicle.plate_number", String::class.java).`as`("plate_number"),
                DSL.count().`as`("total"),
            )
            .from(event)
            .join(vehicle).on(DSL.field("vehicle.id").eq(DSL.field("event.vehicle_id")))
            .where(filter.toCondition("event."))
            .groupBy(DSL.field("vehicle.plate_number"))
            .orderBy(DSL.field("total").desc(), DSL.field("vehicle.plate_number").asc())
            .limit(TOP_PLATE_LIMIT)
            .fetch()
            .map { StatisticsTopPlatePoint(it.get("plate_number", String::class.java)!!, it.get("total", Long::class.java) ?: 0L) }
        StatisticsResponse(filter.range.name, summary, trend, categories, topPlates)
    }

    fun synchronize(actorId: Long, events: List<QueryEventUpload>): List<String> {
        require(events.isNotEmpty()) { "查询事件不能为空" }
        require(events.size <= MAX_SYNC_BATCH_SIZE) { "单次查询事件不能超过${MAX_SYNC_BATCH_SIZE}条" }
        events.forEach { event ->
            UUID.fromString(event.eventId)
            require(event.vehicleId > 0) { "车辆标识无效" }
            require(event.occurredAtEpochMillis > 0) { "查询时间无效" }
        }
        JooqConfiguration.transaction(dataSource) { connection ->
            events.forEach { event ->
                val category = JooqConfiguration.dsl(connection)
                    .select(DSL.field("category", String::class.java))
                    .from(VEHICLES)
                    .where(DSL.field("id").eq(event.vehicleId))
                    .fetchOne(0, String::class.java) ?: throw IllegalArgumentException("车辆档案不存在")
                JooqConfiguration.dsl(connection)
                    .insertInto(VEHICLE_QUERY_EVENTS)
                    .columns(
                        DSL.field("event_id"), DSL.field("actor_id"), DSL.field("vehicle_id"),
                        DSL.field("category"), DSL.field("queried_at"),
                    )
                    .values(
                        UUID.fromString(event.eventId), actorId, event.vehicleId, category,
                        Timestamp.from(Instant.ofEpochMilli(event.occurredAtEpochMillis)),
                    )
                    .onConflict(DSL.field("event_id"))
                    .doNothing()
                    .execute()
            }
        }
        return events.map(QueryEventUpload::eventId)
    }

    fun queryHistory(filter: StatisticsFilter, page: StatisticsHistoryPage): StatisticsHistoryResponse = dataSource.connection.use { connection ->
        val dsl = JooqConfiguration.dsl(connection)
        val event = VEHICLE_QUERY_EVENTS.`as`("event")
        val vehicle = VEHICLES.`as`("vehicle")
        val plateQuery = page.query
        val condition = filter.toCondition("event.").let { base ->
            if (plateQuery == null) base
            else base.and(
                DSL.lower(DSL.field("vehicle.plate_number", String::class.java))
                    .like("%${plateQuery.lowercase()}%"),
            )
        }
        val total = dsl.selectCount()
            .from(event)
            .join(vehicle).on(DSL.field("vehicle.id").eq(DSL.field("event.vehicle_id")))
            .where(condition)
            .fetchOne(0, Int::class.java) ?: 0
        val items = dsl.select(
                DSL.field("event.vehicle_id", Long::class.java).`as`("vehicle_id"),
                DSL.field("vehicle.plate_number", String::class.java).`as`("plate_number"),
                DSL.field("event.category", String::class.java).`as`("category"),
                DSL.field(
                    "CAST(EXTRACT(EPOCH FROM event.queried_at) * 1000 AS BIGINT)",
                    Long::class.java,
                ).`as`("occurred_at_epoch_millis"),
            )
            .from(event)
            .join(vehicle).on(DSL.field("vehicle.id").eq(DSL.field("event.vehicle_id")))
            .where(condition)
            .orderBy(DSL.field("event.queried_at").desc(), DSL.field("event.id").desc())
            .limit(page.limit)
            .offset(page.offset)
            .fetch()
            .map {
                StatisticsHistoryItem(
                    vehicleId = it.get("vehicle_id", Long::class.java)!!,
                    plateNumber = it.get("plate_number", String::class.java)!!,
                    category = it.get("category", String::class.java)!!,
                    occurredAtEpochMillis = it.get("occurred_at_epoch_millis", Long::class.java)!!,
                )
            }
        StatisticsHistoryResponse(items = items, total = total)
    }

    private companion object {
        const val MAX_SYNC_BATCH_SIZE = 200
        const val TOP_PLATE_LIMIT = 5
    }
}

internal data class StatisticsFilter(
    val range: StatisticsRange,
    val category: String?,
    val actorId: Long?,
) {
    fun toCondition(tableAlias: String = ""): org.jooq.Condition {
        val prefix = tableAlias
        var condition = DSL.field(prefix + "queried_at", java.sql.Timestamp::class.java)
            .ge(java.sql.Timestamp.from(range.startAt()))
        if (category != null) {
            condition = condition.and(DSL.field(prefix + "category", String::class.java).eq(category))
        }
        if (actorId != null) {
            condition = condition.and(DSL.field(prefix + "actor_id", Long::class.java).eq(actorId))
        }
        return condition
    }

    companion object {
        fun fromRequest(
            range: String?,
            category: String?,
            scope: String?,
            actorId: Long,
            isPrimaryAdministrator: Boolean,
        ): StatisticsFilter {
            val parsedScope = scope?.uppercase()?.takeIf { it.isNotBlank() } ?: "ME"
            require(parsedScope in setOf("ME", "ALL")) { "统计范围无效" }
            require(parsedScope != "ALL" || isPrimaryAdministrator) { "仅admin账号可以查看全员统计" }
            return StatisticsFilter(
                range = StatisticsRange.fromRequest(range),
                category = category?.trim()?.takeIf { it.isNotEmpty() },
                actorId = if (parsedScope == "ALL") null else actorId,
            )
        }
    }
}

internal enum class StatisticsRange {
    TODAY,
    SEVEN_DAYS,
    THIRTY_DAYS,
    ALL_TIME;

    fun startAt(): Instant = when (this) {
        TODAY -> ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).truncatedTo(ChronoUnit.DAYS).toInstant()
        SEVEN_DAYS -> Instant.now().minus(7, ChronoUnit.DAYS)
        THIRTY_DAYS -> Instant.now().minus(30, ChronoUnit.DAYS)
        ALL_TIME -> Instant.EPOCH
    }

    companion object {
        fun fromRequest(value: String?): StatisticsRange = entries.firstOrNull { it.name == value?.uppercase() } ?: TODAY
    }
}

@Serializable data class StatisticsResponse(
    val range: String,
    val summary: StatisticsSummary,
    val trend: List<StatisticsTrendPoint>,
    val categories: List<StatisticsCategoryPoint>,
    val topPlates: List<StatisticsTopPlatePoint>,
)
@Serializable data class StatisticsSummary(val totalQueries: Long, val distinctPlates: Long, val activeUsers: Long)
@Serializable data class StatisticsTrendPoint(val bucket: String, val queryCount: Long)
@Serializable data class StatisticsCategoryPoint(val category: String, val queryCount: Long)
@Serializable data class StatisticsTopPlatePoint(val plateNumber: String, val queryCount: Long)
@Serializable data class StatisticsHistoryResponse(val items: List<StatisticsHistoryItem>, val total: Int)
@Serializable data class StatisticsHistoryItem(
    val vehicleId: Long,
    val plateNumber: String,
    val category: String,
    val occurredAtEpochMillis: Long,
)
@Serializable internal data class QueryEventSyncRequest(val events: List<QueryEventUpload>)
@Serializable internal data class QueryEventUpload(val eventId: String, val vehicleId: Long, val occurredAtEpochMillis: Long)
@Serializable internal data class QueryEventSyncResponse(val acceptedEventIds: List<String>)

internal data class StatisticsHistoryPage(
    val query: String?,
    val limit: Int,
    val offset: Int,
) {
    companion object {
        fun fromRequest(query: String?, limit: String?, offset: String?): StatisticsHistoryPage {
            val normalizedQuery = query?.filterNot { it.isWhitespace() || it == '·' }?.takeIf(String::isNotBlank)
            val parsedLimit = limit?.toIntOrNull() ?: DEFAULT_LIMIT
            val parsedOffset = offset?.toIntOrNull() ?: 0
            require(parsedLimit in 1..MAX_LIMIT) { "查询记录分页大小无效" }
            require(parsedOffset >= 0) { "查询记录分页偏移无效" }
            return StatisticsHistoryPage(normalizedQuery, parsedLimit, parsedOffset)
        }

        private const val DEFAULT_LIMIT = 50
        private const val MAX_LIMIT = 50
    }
}
