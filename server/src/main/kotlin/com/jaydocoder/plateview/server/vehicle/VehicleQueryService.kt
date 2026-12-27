package com.jaydocoder.plateview.server.vehicle

import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.jooq.tables.LongTermProfiles.LONG_TERM_PROFILES
import com.jaydocoder.plateview.server.jooq.tables.ResidentProfiles.RESIDENT_PROFILES
import com.jaydocoder.plateview.server.jooq.tables.Users.USERS
import com.jaydocoder.plateview.server.jooq.tables.VehicleCatalogChanges.VEHICLE_CATALOG_CHANGES
import com.jaydocoder.plateview.server.jooq.tables.VehicleCatalogState.VEHICLE_CATALOG_STATE
import com.jaydocoder.plateview.server.jooq.tables.VehicleQueryEvents.VEHICLE_QUERY_EVENTS
import com.jaydocoder.plateview.server.jooq.tables.Vehicles.VEHICLES
import java.sql.Connection
import javax.sql.DataSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.jooq.impl.DSL

internal class VehicleQueryService(
    private val dataSource: DataSource,
) {
    fun accessScope(userId: Long): VehicleAccessScope {
        dataSource.connection.use { connection ->
            val dsl = JooqConfiguration.dsl(connection)
            check(dsl.selectOne().from(USERS).where(DSL.field("id").eq(userId)).fetchOne() != null) { "当前账号不存在" }
        }
        val permissions = AuthorizationService(dataSource).effectivePermissions(userId)
        return VehicleAccessScope(
            otherLongTermAccessEnabled = PermissionCode.VEHICLE_LONG_TERM_READ in permissions,
            residentRemarksAccessEnabled = PermissionCode.VEHICLE_RESIDENT_REMARKS_READ in permissions,
        )
    }

    fun search(keyword: String, accessScope: VehicleAccessScope, limit: Int = MAXIMUM_SEARCH_RESULT_COUNT): List<VehicleSearchCandidate> {
        return searchPage(keyword, accessScope, limit).items
    }

    fun searchPage(keyword: String, accessScope: VehicleAccessScope, limit: Int = MAXIMUM_SEARCH_RESULT_COUNT): VehicleSearchPage {
        require(limit in 1..MAXIMUM_SEARCH_RESULT_COUNT) { "车辆搜索数量必须在1至50之间" }
        val normalizedKeyword = normalizeSearchKeyword(keyword)
        return dataSource.connection.use { connection ->
            val items = connection.search(normalizedKeyword, accessScope, limit)
            VehicleSearchPage(
                revision = catalogVersion(catalogRevision(connection), accessScope),
                items = items,
            )
        }
    }

    private fun Connection.search(
        normalizedKeyword: String,
        accessScope: VehicleAccessScope,
        limit: Int,
    ): List<VehicleSearchCandidate> {
        if (isCompletePlateNumber(normalizedKeyword)) {
            queryExactPlate(normalizedKeyword, accessScope, limit).takeIf(List<*>::isNotEmpty)?.let { return it }
        }
        return searchVehicles(normalizedKeyword, accessScope, limit)
            .mapNotNull { it.toSearchCandidate(accessScope).takeIf { candidate -> candidate.isVisibleTo(accessScope) } }
    }

    private fun Connection.queryExactPlate(
        normalizedPlate: String,
        accessScope: VehicleAccessScope,
        limit: Int,
    ): List<VehicleSearchCandidate> = searchExactPlate(normalizedPlate, accessScope, limit)
        .mapNotNull { it.toSearchCandidate(accessScope).takeIf { candidate -> candidate.isVisibleTo(accessScope) } }

    fun findDetail(vehicleId: Long, accessScope: VehicleAccessScope): VehicleDetail? {
        require(vehicleId > 0) { "车辆标识无效" }
        return vehicleDetailQuery(vehicleId, accessScope).fetchOne()?.toVehicleDetail()?.filteredFor(accessScope)
    }

    fun recordQueryEvent(actorId: Long, vehicle: VehicleDetail) {
        dataSource.connection.use { connection ->
            val dsl = JooqConfiguration.dsl(connection)
            dsl.insertInto(VEHICLE_QUERY_EVENTS)
                .columns(
                    DSL.field("actor_id"), DSL.field("vehicle_id"),
                    DSL.field("category"), DSL.field("vehicle_type"),
                )
                .values(actorId, vehicle.id, vehicle.category.name, vehicle.vehicleType)
                .execute()
        }
    }

    fun catalogVersion(accessScope: VehicleAccessScope): Long = catalogVersion(catalogRevision(), accessScope)

    fun catalog(accessScope: VehicleAccessScope, limit: Int, offset: Int): VehicleCatalogPage {
        require(limit in 1..500) { "目录分页大小必须在1到500之间" }
        val revision = catalogVersion(accessScope)
        return dataSource.connection.use { connection ->
            val items = catalogVehicles(accessScope, limit, offset.coerceAtLeast(0))
                .mapNotNull { it.toSearchCandidate(accessScope).takeIf { candidate -> candidate.isVisibleTo(accessScope) } }
            val dsl = JooqConfiguration.dsl(connection)
            val total = dsl.selectCount().from(VEHICLES)
                .where(DSL.field("status", String::class.java).ne("DELETED"))
                .and(
                    if (accessScope.otherLongTermAccessEnabled) {
                        DSL.trueCondition()
                    } else {
                        DSL.field("category", String::class.java).ne("OTHER_LONG_TERM")
                            .or(DSL.field("status", String::class.java).`in`("BLACKLISTED", "STRICT_CHECK"))
                    },
                )
                .fetchOne(0, Int::class.java) ?: 0
            VehicleCatalogPage(revision, total, items)
        }
    }

    fun fullCatalog(accessScope: VehicleAccessScope, expectedRevision: Long, limit: Int, offset: Int): VehicleFullCatalogPage {
        require(expectedRevision >= 0) { "目录版本无效" }
        require(limit in 1..500) { "目录分页大小必须在1到500之间" }
        return repeatableRead { connection ->
            val expectedBits = accessScope.versionBits
            require(expectedRevision % 4L == expectedBits) { "目标目录权限范围与当前账号不一致" }
            val targetRawRevision = expectedRevision / 4L
            val currentRevision = catalogVersion(catalogRevision(connection), accessScope)
            require(expectedRevision <= currentRevision) { "目标目录版本不能高于服务器当前版本" }
            if (connection.hasVehicleConflictAfter(targetRawRevision)) throw VehicleCatalogVersionConflictException()
            val safeOffset = offset.coerceAtLeast(0)
            val items = fullCatalogPage(connection, accessScope, targetRawRevision, limit, safeOffset)
                .mapNotNull { row ->
                val detail = row.toVehicleDetail()
                if (canViewVehicleCandidate(detail.category, detail.status, accessScope)) detail.visibleInCatalogFor(accessScope) else null
            }
            val total = JooqConfiguration.dsl(connection)
                .selectCount()
                .from(VEHICLES)
                .where(DSL.field("status", String::class.java).ne("DELETED"))
                .and(
                    if (accessScope.otherLongTermAccessEnabled) {
                        DSL.trueCondition()
                    } else {
                        DSL.field("category", String::class.java).ne("OTHER_LONG_TERM")
                            .or(DSL.field("status", String::class.java).`in`("BLACKLISTED", "STRICT_CHECK"))
                    },
                )
                .and(DSL.field("created_catalog_revision", Long::class.java).le(targetRawRevision))
                .and(DSL.field("catalog_revision", Long::class.java).le(targetRawRevision))
                .fetchOne(0, Int::class.java) ?: 0
            VehicleFullCatalogPage(expectedRevision, total, items)
        }
    }

    fun changes(
        accessScope: VehicleAccessScope,
        afterRevision: Long,
        afterId: Long,
        targetRevision: Long,
        limit: Int,
    ): VehicleCatalogChangePage = repeatableRead { connection ->
        require(limit in 1..200) { "目录变更分页大小必须在1到200之间" }
        val currentRevision = catalogVersion(catalogRevision(connection), accessScope)
        require(targetRevision <= currentRevision) { "目标目录版本不能高于服务器当前版本" }
        require(targetRevision >= afterRevision) { "目标目录版本不能早于本地版本" }
        val expectedBits = accessScope.versionBits
        if (afterRevision > 0 && afterRevision % 4L != expectedBits) {
            return@repeatableRead VehicleCatalogChangePage(targetRevision, afterRevision, afterId, false, true, emptyList())
        }
        require(targetRevision % 4L == expectedBits) { "目标目录权限范围与当前账号不一致" }
        val afterRawRevision = afterRevision / 4L
        val targetRawRevision = targetRevision / 4L
        val earliestRevision = JooqConfiguration.dsl(connection)
            .select(DSL.min(DSL.field("revision", Long::class.java)))
            .from(VEHICLE_CATALOG_CHANGES)
            .fetchOne(0, Long::class.java)
        if (afterRevision > 0 && earliestRevision != null && afterRawRevision < earliestRevision - 1) {
            return@repeatableRead VehicleCatalogChangePage(targetRevision, afterRevision, afterId, false, true, emptyList())
        }
        val changes = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("revision", Long::class.java),
                DSL.field("entity_id", Long::class.java),
                DSL.field("operation", String::class.java),
            )
            .from(VEHICLE_CATALOG_CHANGES)
            .where(
                DSL.field("revision", Long::class.java).gt(afterRawRevision)
                    .or(
                        DSL.field("revision", Long::class.java).eq(afterRawRevision)
                            .and(DSL.field("entity_id", Long::class.java).gt(afterId.coerceAtLeast(0))),
                    ),
            )
            .and(DSL.field("revision", Long::class.java).le(targetRawRevision))
            .orderBy(DSL.field("revision"), DSL.field("entity_id"))
            .limit(limit + 1)
            .fetch()
            .map { Triple(it.value1()!!, it.value2()!!, it.value3()!!) }
        val page = changes.take(limit)
        if (connection.hasVehicleConflictAfter(targetRawRevision)) {
            throw VehicleCatalogVersionConflictException()
        }
        val items = page.map { (revision, entityId, operation) ->
            val record = if (operation == "UPSERT") findCatalogDetail(entityId, accessScope) else null
            VehicleCatalogChangeItem(
                revision = revision * 4L + expectedBits,
                entityId = entityId,
                operation = if (operation == "UPSERT" && record == null) "REVOKE" else operation,
                record = record,
            )
        }
        VehicleCatalogChangePage(
            catalogVersion = targetRevision,
            nextRevision = items.lastOrNull()?.revision ?: afterRevision,
            nextId = items.lastOrNull()?.entityId ?: afterId,
            hasMore = changes.size > limit,
            fullSyncRequired = false,
            items = items,
        )
    }

    private fun Connection.hasVehicleConflictAfter(targetRevision: Long): Boolean =
        JooqConfiguration.dsl(this)
            .selectOne()
            .from(VEHICLE_CATALOG_CHANGES.`as`("c"))
            .where(DSL.field("c.revision", Long::class.java).gt(targetRevision))
            .and(DSL.field("c.entity_created_revision", Long::class.java).le(targetRevision))
            .limit(1)
            .fetchOne() != null

    private fun <T> repeatableRead(block: (Connection) -> T): T = JooqConfiguration.repeatableRead(dataSource, block)

    private fun catalogRevision(): Long = dataSource.connection.use(::catalogRevision)

    private fun catalogRevision(connection: Connection): Long =
        JooqConfiguration.dsl(connection).select(DSL.field("revision", Long::class.java))
            .from(VEHICLE_CATALOG_STATE)
            .where(DSL.field("id").eq(1))
            .fetchOne(0, Long::class.java) ?: error("车辆目录状态尚未初始化")

    private fun catalogVersion(revision: Long, accessScope: VehicleAccessScope): Long = revision * 4L + accessScope.versionBits

    private fun normalizeSearchKeyword(keyword: String): String {
        val normalizedKeyword = normalizePlate(keyword)
        if (normalizedKeyword.length < MINIMUM_SEARCH_KEYWORD_LENGTH) {
            throw VehicleSearchKeywordException()
        }
        return normalizedKeyword
    }

    private fun org.jooq.Record.toSearchCandidate(accessScope: VehicleAccessScope): VehicleSearchCandidate {
        val category = VehicleCategory.valueOf(get("category", String::class.java)!!)
        val detailAccessible = canViewVehicleDetail(category, accessScope)
        return VehicleSearchCandidate(
            id = get("id", Long::class.java)!!,
            plateNumber = get("plate_number", String::class.java)!!,
            category = category,
            organizationName = get("organization_name", String::class.java).takeIf { detailAccessible },
            plateColor = get("plate_color", String::class.java).takeIf { detailAccessible },
            status = get("status", String::class.java)!!,
            detailAccessible = detailAccessible,
        )
    }

    private fun findCatalogDetail(vehicleId: Long, accessScope: VehicleAccessScope): VehicleDetail? =
        catalogDetailQuery(vehicleId, accessScope).fetchOne()?.toVehicleDetail()?.visibleInCatalogFor(accessScope)

    private fun org.jooq.Record.toVehicleDetail(): VehicleDetail {
        val category = VehicleCategory.valueOf(get("category", String::class.java)!!)
        return VehicleDetail(
            id = get("id", Long::class.java)!!,
            plateNumber = get("plate_number", String::class.java)!!,
            normalizedPlate = get("normalized_plate", String::class.java)!!,
            category = category,
            vehicleType = get("vehicle_type", String::class.java),
            status = get("status", String::class.java)!!,
            attributes = Json.parseToJsonElement(get("attributes", String::class.java)!!).jsonObject,
            residentProfile = if (category != VehicleCategory.RESIDENT || get("resident_profile_id", Long::class.java) == null) null else ResidentVehicleProfile(
                ownerName = get("owner_name", String::class.java),
                identityCardNumber = get("identity_card_number", String::class.java),
                contactPhone = get("contact_phone", String::class.java),
                remarks = get("resident_remarks", String::class.java),
            ),
            longTermProfile = if (get("long_term_profile_id", Long::class.java) == null) null else LongTermVehicleProfile(
                organizationName = get("organization_name", String::class.java),
                passHolder = get("pass_holder", String::class.java),
                passageDetails = get("passage_details", String::class.java),
                remarks = get("long_term_remarks", String::class.java),
            ),
        )
    }


    private fun searchVehicles(
        normalizedKeyword: String,
        accessScope: VehicleAccessScope,
        limit: Int,
    ): List<org.jooq.Record> {
        val dsl = JooqConfiguration.dsl(dataSource)
        val statusRank = DSL.field(
            "CASE WHEN status = 'ACTIVE' THEN 0 ELSE 1 END",
            Int::class.java,
        )
        val categoryRank = DSL.field(
            "CASE WHEN category = ? THEN 0 ELSE 1 END",
            Int::class.java,
            VehicleCategory.RESIDENT.name,
        )
        val matchRank = DSL.field(
            "CASE WHEN normalized_plate = ? THEN 0 WHEN normalized_plate LIKE ? THEN 1 ELSE 2 END",
            Int::class.java,
            normalizedKeyword,
            "$normalizedKeyword%",
        )
        val plateLength = DSL.field("LENGTH(normalized_plate)", Int::class.java)
        val keywordCondition = DSL.field("normalized_plate", String::class.java).eq(normalizedKeyword)
            .or(DSL.field("searchable_text", String::class.java).like("%$normalizedKeyword%"))
        val statusCondition = DSL.field("status", String::class.java).ne(DELETED)
        val visibilityCondition = if (accessScope.otherLongTermAccessEnabled) DSL.trueCondition()
        else DSL.field("category", String::class.java).ne(OTHER_LONG_TERM)
            .or(DSL.field("status", String::class.java).`in`("BLACKLISTED", "STRICT_CHECK"))
        val condition = keywordCondition.and(statusCondition).and(visibilityCondition)
        val candidates = dsl.select(
                DSL.field("id", Long::class.java).`as`("id"),
                statusRank.`as`("status_rank"),
                categoryRank.`as`("category_rank"),
                matchRank.`as`("match_rank"),
                plateLength.`as`("plate_length"),
                DSL.field("normalized_plate", String::class.java).`as`("normalized_plate"),
            )
            .from(VEHICLES)
            .where(condition)
            .orderBy(
                DSL.field("status_rank"), DSL.field("category_rank"), DSL.field("match_rank"),
                DSL.field("plate_length"), DSL.field("normalized_plate"), DSL.field("id"),
            )
            .limit(limit)
            .asTable("c", "id", "status_rank", "category_rank", "match_rank", "plate_length", "normalized_plate")
        return dsl.select(
                DSL.field("v.id", Long::class.java).`as`("id"),
                DSL.field("v.plate_number", String::class.java).`as`("plate_number"),
                DSL.field("v.category", String::class.java).`as`("category"),
                DSL.field("v.status", String::class.java).`as`("status"),
                DSL.field("v.attributes ->> 'plateColor'", String::class.java).`as`("plate_color"),
                DSL.field("lp.organization_name", String::class.java).`as`("organization_name"),
            )
            .from(candidates)
            .join(VEHICLES.`as`("v")).on(DSL.field("v.id", Long::class.java).eq(DSL.field("c.id", Long::class.java)))
            .leftJoin(LONG_TERM_PROFILES.`as`("lp"))
            .on(DSL.field("lp.vehicle_id", Long::class.java).eq(DSL.field("v.id", Long::class.java)))
            .orderBy(
                DSL.field("c.status_rank"), DSL.field("c.category_rank"), DSL.field("c.match_rank"),
                DSL.field("c.plate_length"), DSL.field("c.normalized_plate"), DSL.field("v.id"),
            )
            .fetch()
    }

    private fun searchExactPlate(
        normalizedPlate: String,
        accessScope: VehicleAccessScope,
        limit: Int,
    ): List<org.jooq.Record> {
        val dsl = JooqConfiguration.dsl(dataSource)
        val statusRank = DSL.field("CASE WHEN v.status = 'ACTIVE' THEN 0 ELSE 1 END", Int::class.java)
        val categoryRank = DSL.field(
            "CASE WHEN v.category = ? THEN 0 ELSE 1 END",
            Int::class.java,
            VehicleCategory.RESIDENT.name,
        )
        return dsl.select(
                DSL.field("v.id", Long::class.java).`as`("id"),
                DSL.field("v.plate_number", String::class.java).`as`("plate_number"),
                DSL.field("v.category", String::class.java).`as`("category"),
                DSL.field("v.status", String::class.java).`as`("status"),
                DSL.field("v.attributes ->> 'plateColor'", String::class.java).`as`("plate_color"),
                DSL.field("lp.organization_name", String::class.java).`as`("organization_name"),
            )
            .from(VEHICLES.`as`("v"))
            .leftJoin(LONG_TERM_PROFILES.`as`("lp"))
            .on(DSL.field("lp.vehicle_id", Long::class.java).eq(DSL.field("v.id", Long::class.java)))
            .where(DSL.field("v.normalized_plate", String::class.java).eq(normalizedPlate))
            .and(DSL.field("v.status", String::class.java).ne(DELETED))
            .and(
                if (accessScope.otherLongTermAccessEnabled) DSL.trueCondition()
                else DSL.field("v.category", String::class.java).ne(OTHER_LONG_TERM)
                    .or(DSL.field("v.status", String::class.java).`in`("BLACKLISTED", "STRICT_CHECK")),
            )
            .orderBy(statusRank, categoryRank, DSL.field("v.id"))
            .limit(limit)
            .fetch()
    }

    private fun catalogVehicles(
        accessScope: VehicleAccessScope,
        limit: Int,
        offset: Int,
    ): List<org.jooq.Record> {
        val dsl = JooqConfiguration.dsl(dataSource)
        return dsl.select(
                DSL.field("v.id", Long::class.java).`as`("id"),
                DSL.field("v.plate_number", String::class.java).`as`("plate_number"),
                DSL.field("v.category", String::class.java).`as`("category"),
                DSL.field("v.status", String::class.java).`as`("status"),
                DSL.field("v.attributes ->> 'plateColor'", String::class.java).`as`("plate_color"),
                DSL.field("lp.organization_name", String::class.java).`as`("organization_name"),
            )
            .from(VEHICLES.`as`("v"))
            .leftJoin(LONG_TERM_PROFILES.`as`("lp"))
            .on(DSL.field("lp.vehicle_id", Long::class.java).eq(DSL.field("v.id", Long::class.java)))
            .where(DSL.field("v.status", String::class.java).ne(DELETED))
            .and(
                if (accessScope.otherLongTermAccessEnabled) DSL.trueCondition()
                else DSL.field("v.category", String::class.java).ne(OTHER_LONG_TERM)
                    .or(DSL.field("v.status", String::class.java).`in`("BLACKLISTED", "STRICT_CHECK")),
            )
            .orderBy(
                DSL.field("CASE WHEN v.status = 'ACTIVE' THEN 0 ELSE 1 END", Int::class.java),
                DSL.field("v.normalized_plate"),
                DSL.field("v.id"),
            )
            .limit(limit)
            .offset(offset)
            .fetch()
    }

    private fun vehicleDetailQuery(vehicleId: Long, accessScope: VehicleAccessScope): org.jooq.SelectQuery<org.jooq.Record> =
        vehicleDetailSelect(
            condition = vehicleVisibilityCondition(accessScope, includeBlacklisted = false)
                .and(DSL.field("v.id", Long::class.java).eq(vehicleId))
                .and(DSL.field("v.status", String::class.java).ne(DELETED)),
            ordered = false,
            dsl = JooqConfiguration.dsl(dataSource),
        )

    private fun catalogDetailQuery(vehicleId: Long, accessScope: VehicleAccessScope): org.jooq.SelectQuery<org.jooq.Record> {
        return vehicleDetailSelect(
            condition = vehicleVisibilityCondition(accessScope, includeBlacklisted = true)
                .and(DSL.field("v.id", Long::class.java).eq(vehicleId))
                .and(DSL.field("v.status", String::class.java).ne(DELETED)),
            ordered = false,
            dsl = JooqConfiguration.dsl(dataSource),
        )
    }
    private fun fullCatalogPage(
        connection: Connection,
        accessScope: VehicleAccessScope,
        targetRawRevision: Long,
        limit: Int,
        offset: Int,
    ): List<org.jooq.Record> = vehicleDetailSelect(
        condition = vehicleVisibilityCondition(accessScope, includeBlacklisted = true)
            .and(DSL.field("v.status", String::class.java).ne(DELETED))
            .and(DSL.field("v.created_catalog_revision", Long::class.java).le(targetRawRevision))
            .and(DSL.field("v.catalog_revision", Long::class.java).le(targetRawRevision)),
        ordered = true,
        dsl = JooqConfiguration.dsl(connection),
        limit = limit,
        offset = offset,
    ).fetch()

    private fun vehicleVisibilityCondition(accessScope: VehicleAccessScope, includeBlacklisted: Boolean): org.jooq.Condition =
        if (accessScope.otherLongTermAccessEnabled) DSL.trueCondition()
        else if (includeBlacklisted) {
            DSL.field("v.category", String::class.java).ne(OTHER_LONG_TERM)
                .or(DSL.field("v.status", String::class.java).`in`("BLACKLISTED", "STRICT_CHECK"))
        } else {
            DSL.field("v.category", String::class.java).ne(OTHER_LONG_TERM)
        }

    private fun vehicleDetailSelect(
        condition: org.jooq.Condition,
        ordered: Boolean,
        dsl: org.jooq.DSLContext,
        limit: Int? = null,
        offset: Int? = null,
    ): org.jooq.SelectQuery<org.jooq.Record> {
        val query = dsl.selectQuery()
        query.addSelect(
            DSL.field("v.id", Long::class.java).`as`("id"),
            DSL.field("v.plate_number", String::class.java).`as`("plate_number"),
            DSL.field("v.normalized_plate", String::class.java).`as`("normalized_plate"),
            DSL.field("v.category", String::class.java).`as`("category"),
            DSL.field("v.vehicle_type", String::class.java).`as`("vehicle_type"),
            DSL.field("v.status", String::class.java).`as`("status"),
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
        query.addFrom(VEHICLES.`as`("v"))
        query.addJoin(
            RESIDENT_PROFILES.`as`("rp"),
            org.jooq.JoinType.LEFT_OUTER_JOIN,
            DSL.field("rp.vehicle_id", Long::class.java).eq(DSL.field("v.id", Long::class.java)),
        )
        query.addJoin(
            LONG_TERM_PROFILES.`as`("lp"),
            org.jooq.JoinType.LEFT_OUTER_JOIN,
            DSL.field("lp.vehicle_id", Long::class.java).eq(DSL.field("v.id", Long::class.java)),
        )
        query.addConditions(condition)
        if (ordered) {
            query.addOrderBy(
                DSL.field("CASE WHEN v.status = 'ACTIVE' THEN 0 ELSE 1 END", Int::class.java),
                DSL.field("v.normalized_plate"),
                DSL.field("v.id"),
            )
        }
        if (limit != null) query.addLimit(limit)
        if (offset != null) query.addOffset(offset)
        return query
    }

    private companion object {
        const val OTHER_LONG_TERM = "OTHER_LONG_TERM"
        const val DELETED = "DELETED"
        const val ACTIVE = "ACTIVE"
    }
}

internal fun VehicleSearchCandidate.isVisibleTo(accessScope: VehicleAccessScope): Boolean =
    canViewVehicleCandidate(category, status, accessScope)

@Serializable
internal data class VehicleSearchCandidate(
    val id: Long,
    val plateNumber: String,
    val category: VehicleCategory,
    val organizationName: String?,
    val plateColor: String?,
    val status: String,
    val detailAccessible: Boolean,
)

@Serializable
internal data class VehicleDetail(
    val id: Long,
    val plateNumber: String,
    val normalizedPlate: String,
    val category: VehicleCategory,
    val vehicleType: String?,
    val status: String,
    val attributes: JsonObject,
    val residentProfile: ResidentVehicleProfile?,
    val longTermProfile: LongTermVehicleProfile?,
    val detailAccessible: Boolean = true,
)

@Serializable
internal data class ResidentVehicleProfile(
    val ownerName: String?,
    val identityCardNumber: String?,
    val contactPhone: String?,
    val remarks: String?,
)

@Serializable
internal data class LongTermVehicleProfile(
    val organizationName: String?,
    val passHolder: String?,
    val passageDetails: String?,
    val remarks: String?,
)

@Serializable
internal data class VehicleCatalogPage(val revision: Long, val total: Int, val items: List<VehicleSearchCandidate>)
internal data class VehicleSearchPage(val revision: Long, val items: List<VehicleSearchCandidate>)

@Serializable

internal data class VehicleFullCatalogPage(val revision: Long, val total: Int, val items: List<VehicleDetail>)
internal data class VehicleCatalogChangeItem(
    val revision: Long,
    val entityId: Long,
    val operation: String,
    val record: VehicleDetail?,
)
internal data class VehicleCatalogChangePage(
    val catalogVersion: Long,
    val nextRevision: Long,
    val nextId: Long,
    val hasMore: Boolean,
    val fullSyncRequired: Boolean,
    val items: List<VehicleCatalogChangeItem>,
)

internal data class VehicleAccessScope(
    val otherLongTermAccessEnabled: Boolean,
    val residentRemarksAccessEnabled: Boolean,
) {
    val versionBits: Long
        get() = (if (otherLongTermAccessEnabled) 2L else 0L) + (if (residentRemarksAccessEnabled) 1L else 0L)

    companion object {
        fun fullAccess() = VehicleAccessScope(otherLongTermAccessEnabled = true, residentRemarksAccessEnabled = true)
    }
}

internal fun VehicleDetail.filteredFor(accessScope: VehicleAccessScope): VehicleDetail =
    if (accessScope.residentRemarksAccessEnabled) this else copy(residentProfile = residentProfile?.copy(remarks = null))

internal fun canViewVehicleCandidate(category: VehicleCategory, status: String, accessScope: VehicleAccessScope): Boolean =
    canViewVehicleDetail(category, accessScope) || status == "BLACKLISTED" || status == "STRICT_CHECK"

internal fun canViewVehicleDetail(category: VehicleCategory, accessScope: VehicleAccessScope): Boolean =
    category != VehicleCategory.OTHER_LONG_TERM || accessScope.otherLongTermAccessEnabled

internal fun VehicleDetail.visibleInCatalogFor(accessScope: VehicleAccessScope): VehicleDetail =
    if (canViewVehicleDetail(category, accessScope)) {
        filteredFor(accessScope)
    } else {
        copy(
            vehicleType = null,
            attributes = JsonObject(emptyMap()),
            residentProfile = null,
            longTermProfile = null,
            detailAccessible = false,
        )
    }

internal class VehicleSearchKeywordException : RuntimeException("请输入至少一个车牌、姓名或单位字符")

internal class VehicleCatalogVersionConflictException : RuntimeException("车辆目录已更新，请重新同步")

internal class VehicleNotFoundException : RuntimeException()
