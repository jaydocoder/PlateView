package com.jaydocoder.plateview.server.imports

import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.jooq.tables.ImportBatches.IMPORT_BATCHES
import com.jaydocoder.plateview.server.jooq.tables.ImportEffects.IMPORT_EFFECTS
import com.jaydocoder.plateview.server.jooq.tables.ImportRows.IMPORT_ROWS
import com.jaydocoder.plateview.server.jooq.tables.LongTermProfiles.LONG_TERM_PROFILES
import com.jaydocoder.plateview.server.jooq.tables.ResidentProfiles.RESIDENT_PROFILES
import com.jaydocoder.plateview.server.jooq.tables.Vehicles.VEHICLES
import java.security.MessageDigest
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import javax.sql.DataSource
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jooq.Record
import org.jooq.impl.DSL

internal class ImportWorkflowService(
    private val dataSource: DataSource,
    private val parser: ExcelImportParser = ExcelImportParser(),
) {
    fun preview(fileName: String, bytes: ByteArray, actorId: Long): ImportBatchView {
        require(bytes.isNotEmpty()) { "导入文件不能为空" }
        require(bytes.size <= MAX_FILE_SIZE_BYTES) { "导入文件不能超过10MB" }
        val parsedRows = parser.parse(bytes)
        if (parsedRows.isEmpty()) throw ImportFileInvalidException("未识别到可导入的工作表或数据行")
        require(parsedRows.size <= MAX_IMPORT_ROWS) { "导入行数不能超过10000条" }

        return dataSource.inTransaction { connection ->
            val classifiedRows = classifyRows(connection, parsedRows)
            val stats = classifiedRows.toStats()
            val batchId = insertBatch(connection, fileName, sha256(bytes), stats, actorId)
            val storedRows = classifiedRows.map { row -> row.toView(insertRow(connection, batchId, row, actorId)) }
            ImportBatchView(
                id = batchId,
                sourceFileName = fileName,
                status = "VALIDATED",
                stats = stats,
                createdAt = null,
                publishedAt = null,
                rollbackAt = null,
                rowTotal = storedRows.count(ImportRowView::isReviewable),
                rows = storedRows.filter(ImportRowView::isReviewable).take(INITIAL_PREVIEW_PAGE_SIZE),
            )
        }
    }

    fun getBatch(batchId: Long, limit: Int, offset: Int, filter: ImportRowFilter = ImportRowFilter.REVIEW): ImportBatchView {
        require(limit in 1..MAX_PAGE_SIZE) { "每页记录数必须在1到500之间" }
        require(offset >= 0) { "分页偏移量不能为负数" }
        return dataSource.connection.use { connection ->
            val batch = findBatch(connection, batchId) ?: throw ImportBatchNotFoundException()
            batch.toView(
                stats = readStats(connection, batchId),
                rows = readRows(connection, batchId, limit, offset, filter),
                rowTotal = countRows(connection, batchId, filter),
            )
        }
    }

    fun getRowDetail(batchId: Long, rowId: Long): ImportRowDetailView = dataSource.connection.use { connection ->
        readRowDetail(connection, batchId, rowId) ?: throw ImportWorkflowConflictException("IMPORT_ROW_NOT_FOUND", "导入行不存在")
    }

    fun updateResolutions(batchId: Long, changes: List<ImportRowResolutionChange>, actorId: Long): ImportBatchView {
        require(changes.isNotEmpty()) { "至少需要提交一条行处置" }
        require(changes.map(ImportRowResolutionChange::rowId).distinct().size == changes.size) { "行处置不能包含重复记录" }
        dataSource.inTransaction { connection ->
            ensureStatus(lockBatch(connection, batchId), "VALIDATED")
            changes.forEach { change ->
                validateResolution(lockRow(connection, batchId, change.rowId), change.resolution)
                JooqConfiguration.dsl(connection).update(IMPORT_ROWS)
                    .set(DSL.field("resolution", String::class.java), change.resolution.name)
                    .set(DSL.field("updated_by", Long::class.java), actorId)
                    .where(DSL.field("id").eq(change.rowId))
                    .execute()
            }
        }
        return getBatch(batchId, MAX_PAGE_SIZE, 0)
    }

    fun publish(batchId: Long, actorId: Long): ImportBatchView {
        dataSource.inTransaction { connection ->
            val publishMode = prepareImportPublish(lockBatch(connection, batchId).status)
            ensureImportReadyToPublish(countPendingReviewRows(connection, batchId))
            val rows = publishableRows(connection, batchId)
            if (rows.isEmpty()) throw ImportWorkflowConflictException("IMPORT_NOTHING_TO_PUBLISH", "当前批次没有可发布的数据")
            if (publishMode == ImportPublishMode.REPUBLISH) {
                clearRollbackEffects(connection, batchId)
                restoreBatchForRepublish(connection, batchId, actorId)
            }
            rows.forEach { row ->
                val vehicleId = when (row.plannedAction) {
                    ImportPlannedAction.CREATE -> publishCreate(connection, batchId, row, actorId)
                    ImportPlannedAction.UPDATE -> publishUpdate(connection, batchId, row, actorId)
                    ImportPlannedAction.DEACTIVATE -> publishDeactivate(connection, batchId, row, actorId)
                    ImportPlannedAction.REACTIVATE -> publishReactivate(connection, batchId, row, actorId)
                    ImportPlannedAction.SKIP, ImportPlannedAction.NONE -> throw ImportWorkflowConflictException("IMPORT_ROW_NOT_PUBLISHABLE", "导入行不允许发布")
                }
                JooqConfiguration.dsl(connection).update(IMPORT_ROWS)
                    .set(DSL.field("result_status", String::class.java), "PUBLISHED")
                    .set(DSL.field("published_vehicle_id", Long::class.java), vehicleId)
                    .set(DSL.field("vehicle_id", Long::class.java), vehicleId)
                    .set(DSL.field("updated_by", Long::class.java), actorId)
                    .where(DSL.field("id").eq(row.id))
                    .execute()
            }
            JooqConfiguration.dsl(connection).update(IMPORT_BATCHES)
                .set(DSL.field("status", String::class.java), "PUBLISHED")
                .set(DSL.field("published_at", java.sql.Timestamp::class.java), java.sql.Timestamp.from(Instant.now()))
                .set(DSL.field("published_by", Long::class.java), actorId)
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).add(1))
                .where(DSL.field("id").eq(batchId))
                .execute()
        }
        return getBatch(batchId, MAX_PAGE_SIZE, 0)
    }

    fun rollback(batchId: Long, actorId: Long): ImportBatchView {
        dataSource.inTransaction { connection ->
            ensureStatus(lockBatch(connection, batchId), "PUBLISHED")
            val effects = loadEffectsForRollback(connection, batchId)
            if (effects.isEmpty()) throw ImportWorkflowConflictException("IMPORT_ROLLBACK_UNAVAILABLE", "当前批次没有可回滚的数据")
            effects.forEach { effect -> validateRollbackEffect(connection, batchId, effect) }
            effects.forEach { effect -> rollbackEffect(connection, effect, actorId) }
            JooqConfiguration.dsl(connection).update(IMPORT_BATCHES)
                .set(DSL.field("status", String::class.java), "ROLLED_BACK")
                .set(DSL.field("rollback_at", java.sql.Timestamp::class.java), java.sql.Timestamp.from(Instant.now()))
                .set(DSL.field("rollback_by", Long::class.java), actorId)
                .set(DSL.field("updated_by", Long::class.java), actorId)
                .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).add(1))
                .where(DSL.field("id").eq(batchId))
                .execute()
        }
        return getBatch(batchId, MAX_PAGE_SIZE, 0)
    }

    private fun classifyRows(connection: Connection, parsedRows: List<ParsedImportRow>): List<ParsedImportRow> {
        val normalizedPlates = parsedRows.mapNotNull { it.vehicle.normalizedPlate }.distinct()
        val existingVehicles = findExistingVehicles(connection, normalizedPlates)
        val handledPlates = mutableSetOf<String>()
        val classifiedRows = parsedRows.map { row ->
            val normalizedPlate = row.vehicle.normalizedPlate
            if (row.resultStatus == ImportResultStatus.ERROR || normalizedPlate == null) return@map row
            if (!handledPlates.add(normalizedPlate)) {
                return@map row.copy(
                    resultStatus = ImportResultStatus.DUPLICATE,
                    plannedAction = ImportPlannedAction.SKIP,
                    resolution = ImportResolution.SKIP,
                    warningMessage = appendMessage(row.warningMessage, "与同一批次的前序车牌重复，默认跳过"),
                )
            }
            val candidates = existingVehicles[normalizedPlate].orEmpty()
            val activeVehicle = candidates.singleOrNull { it.status == "ACTIVE" }
            if (activeVehicle != null) {
                return@map classifyExistingVehicle(row, activeVehicle, ImportPlannedAction.UPDATE)
            }
            val protectedVehicles = candidates.filter { isProtectedVehicleStatus(it.status) }
            if (protectedVehicles.size == 1) {
                // 黑名单/严查档案仍是同一车牌的正式档案。重新导入只更新其资料，
                // 保留原风险状态，禁止创建新的 ACTIVE 副本绕过管控。
                return@map classifyExistingVehicle(row, protectedVehicles.single(), ImportPlannedAction.UPDATE)
            }
            if (protectedVehicles.size > 1) {
                return@map row.copy(
                    resultStatus = ImportResultStatus.ERROR,
                    plannedAction = ImportPlannedAction.NONE,
                    resolution = ImportResolution.ERROR,
                    errorMessage = appendMessage(row.errorMessage, "同一车牌存在多条严查或拉黑档案，无法自动合并"),
                )
            }
            val inactiveVehicles = candidates.filter { it.status == "INACTIVE" }
            when (inactiveVehicles.size) {
                0 -> row
                1 -> classifyExistingVehicle(row, inactiveVehicles.single(), ImportPlannedAction.REACTIVATE)
                else -> row.copy(
                    resultStatus = ImportResultStatus.ERROR,
                    plannedAction = ImportPlannedAction.NONE,
                    resolution = ImportResolution.ERROR,
                    errorMessage = appendMessage(row.errorMessage, "存在多条同车牌失效历史档案，无法自动恢复"),
                )
            }
        }
        val coveredCategories = parsedRows.mapNotNull { it.vehicle.category }.toSet()
        val presentPlates = parsedRows.mapNotNull { it.vehicle.normalizedPlate }.toSet()
        val missingRows = findActiveVehiclesMissingFromImport(connection, coveredCategories, presentPlates).mapIndexed { diffIndex, existing ->
            val source = systemDiffSourceIdentity(diffIndex)
            val vehicle = existing.toParsedVehicle()
            ParsedImportRow(
                sourceSheetName = source.sheetName,
                sourceRowNumber = source.rowNumber,
                sourceItemIndex = source.itemIndex,
                rawValues = JsonObject(emptyMap()),
                vehicle = vehicle,
                resultStatus = ImportResultStatus.VALID,
                plannedAction = ImportPlannedAction.DEACTIVATE,
                resolution = ImportResolution.PENDING,
                warningMessage = "本次导入的${existing.category.displayName}数据中未出现该车牌，请确认是否失效",
                beforeValues = existing.toComparisonValues(),
            )
        }
        return classifiedRows + missingRows
    }

    private fun classifyExistingVehicle(
        row: ParsedImportRow,
        existing: ExistingVehicle,
        action: ImportPlannedAction,
    ): ParsedImportRow {
        val sourceVehicle = row.vehicle.copy(sourceVehicleId = existing.id, sourceVehicleVersion = existing.version)
        return if (existing.hasSameContent(sourceVehicle) && action == ImportPlannedAction.UPDATE) {
            row.copy(
                vehicle = sourceVehicle,
                resultStatus = ImportResultStatus.DUPLICATE,
                plannedAction = ImportPlannedAction.SKIP,
                resolution = ImportResolution.SKIP,
                warningMessage = appendMessage(row.warningMessage, "正式库已存在相同数据，默认跳过"),
                beforeValues = existing.toComparisonValues(),
            )
        } else {
            row.copy(
                vehicle = sourceVehicle,
                resultStatus = ImportResultStatus.DUPLICATE,
                plannedAction = action,
                resolution = ImportResolution.PENDING,
                warningMessage = appendMessage(
                    row.warningMessage,
                    if (action == ImportPlannedAction.REACTIVATE) "正式库存在失效档案，请确认恢复有效"
                    else if (isProtectedVehicleStatus(existing.status)) "正式库存在拉黑或严查档案，将保留原风险状态并更新资料"
                    else "正式库存在同车牌数据，请确认是否更新",
                ),
                beforeValues = existing.toComparisonValues(),
            )
        }
    }

    private fun insertBatch(
        connection: Connection,
        fileName: String,
        checksum: String,
        stats: ImportBatchStats,
        actorId: Long,
    ): Long = JooqConfiguration.dsl(connection).insertInto(IMPORT_BATCHES)
        .set(DSL.field("source_file_name", String::class.java), fileName.take(255))
        .set(DSL.field("source_checksum", String::class.java), checksum)
        .set(DSL.field("status", String::class.java), "VALIDATED")
        .set(DSL.field("total_rows", Int::class.java), stats.totalRows)
        .set(DSL.field("valid_rows", Int::class.java), stats.newRows)
        .set(DSL.field("duplicate_rows", Int::class.java), stats.duplicateRows)
        .set(DSL.field("error_rows", Int::class.java), stats.errorRows)
        .set(DSL.field("created_by", Long::class.java), actorId)
        .set(DSL.field("updated_by", Long::class.java), actorId)
        .returning(DSL.field("id"))
        .fetchOne(0, Long::class.java)!!

    private fun insertRow(connection: Connection, batchId: Long, row: ParsedImportRow, actorId: Long): Long = JooqConfiguration.dsl(connection)
        .insertInto(IMPORT_ROWS)
        .set(DSL.field("import_batch_id", Long::class.java), batchId)
        .set(DSL.field("source_sheet_name", String::class.java), row.sourceSheetName)
        .set(DSL.field("source_row_number", Int::class.java), row.sourceRowNumber)
        .set(DSL.field("source_item_index", Int::class.java), row.sourceItemIndex)
        .set(JSONB_COLUMN("raw_values"), jsonb(Json.encodeToString(row.rawValues)))
        .set(JSONB_COLUMN("parsed_values"), jsonb(Json.encodeToString(row.vehicle.toJson())))
        .set(DSL.field("result_status", String::class.java), row.resultStatus.name)
        .set(DSL.field("planned_action", String::class.java), row.plannedAction.name)
        .set(DSL.field("resolution", String::class.java), row.resolution.name)
        .set(DSL.field("error_message", String::class.java), row.errorMessage)
        .set(DSL.field("warning_message", String::class.java), row.warningMessage)
        .set(JSONB_COLUMN("before_values"), jsonb(row.beforeValues?.let { Json.encodeToString(it) }))
        .set(DSL.field("created_by", Long::class.java), actorId)
        .set(DSL.field("updated_by", Long::class.java), actorId)
        .returning(DSL.field("id"))
        .fetchOne(0, Long::class.java)!!

    private fun readRows(
        connection: Connection,
        batchId: Long,
        limit: Int,
        offset: Int,
        filter: ImportRowFilter,
    ): List<ImportRowView> = JooqConfiguration.dsl(connection).select(
        DSL.field("id", Long::class.java),
        DSL.field("source_sheet_name", String::class.java),
        DSL.field("source_row_number", Int::class.java),
        DSL.field("source_item_index", Int::class.java),
        DSL.field("parsed_values::text", String::class.java),
        DSL.field("result_status", String::class.java),
        DSL.field("planned_action", String::class.java),
        DSL.field("resolution", String::class.java),
        DSL.field("error_message", String::class.java),
        DSL.field("warning_message", String::class.java),
    ).from(IMPORT_ROWS)
        .where(DSL.field("import_batch_id").eq(batchId))
        .and(filter.jooqCondition())
        .orderBy(
            DSL.field("CASE WHEN resolution = 'PENDING' THEN 0 ELSE 1 END"),
            DSL.field("CASE WHEN source_sheet_name = '$SYSTEM_DIFF_SOURCE' THEN 1 ELSE 0 END"),
            DSL.field("source_sheet_name"),
            DSL.field("source_row_number"),
            DSL.field("source_item_index"),
            DSL.field("id"),
        )
        .limit(limit).offset(offset)
        .fetch { it.toRowView() }

    private fun countRows(connection: Connection, batchId: Long, filter: ImportRowFilter): Int =
        JooqConfiguration.dsl(connection).selectCount().from(IMPORT_ROWS)
            .where(DSL.field("import_batch_id").eq(batchId))
            .and(filter.jooqCondition())
            .fetchOne(0, Int::class.java) ?: 0

    private fun countPendingReviewRows(connection: Connection, batchId: Long): Int =
        JooqConfiguration.dsl(connection).selectCount().from(IMPORT_ROWS)
            .where(DSL.field("import_batch_id").eq(batchId))
            .and(DSL.field("resolution").eq("PENDING"))
            .fetchOne(0, Int::class.java) ?: 0

    private fun readRowDetail(connection: Connection, batchId: Long, rowId: Long): ImportRowDetailView? =
        JooqConfiguration.dsl(connection).select(
            DSL.field("id", Long::class.java),
            DSL.field("source_sheet_name", String::class.java),
            DSL.field("source_row_number", Int::class.java),
            DSL.field("source_item_index", Int::class.java),
            DSL.field("parsed_values::text", String::class.java),
            DSL.field("result_status", String::class.java),
            DSL.field("planned_action", String::class.java),
            DSL.field("resolution", String::class.java),
            DSL.field("error_message", String::class.java),
            DSL.field("warning_message", String::class.java),
            DSL.field("raw_values::text", String::class.java),
            DSL.field("before_values::text", String::class.java),
        ).from(IMPORT_ROWS)
            .where(DSL.field("import_batch_id").eq(batchId))
            .and(DSL.field("id").eq(rowId))
            .fetchOne()
            ?.let { record ->
                val vehicle = ParsedVehicle.fromJson(record.get(4, String::class.java))
                val row = record.toRowView(offset = 0)
                val action = ImportPlannedAction.valueOf(row.plannedAction)
                val beforeValues = record.get(11, String::class.java)
                    ?.let { Json.parseToJsonElement(it).jsonObject }
                    ?: JsonObject(emptyMap())
                val afterValues = vehicle.toComparisonValues(
                    status = if (action == ImportPlannedAction.DEACTIVATE) "INACTIVE" else "ACTIVE",
                )
                ImportRowDetailView(
                    row = row,
                    sections = buildDiffSections(beforeValues, afterValues),
                    sourceValues = Json.parseToJsonElement(record.get(10, String::class.java)).jsonObject
                        .entries
                        .sortedBy { it.key }
                        .mapNotNull { (label, value) -> value.jsonPrimitive.content.takeIf(String::isNotBlank)?.let { ImportSourceValue(label, it) } },
                )
            }

    private fun buildDiffSections(before: JsonObject, after: JsonObject): List<ImportDiffSection> = buildList {
        addSection("车辆信息", before, after, VEHICLE_FIELDS)
        addSection("状态变化", before, after, STATUS_FIELDS)
        addSection("身份或单位信息", before, after, PROFILE_FIELDS)
        addAttributeSection(before, after)
    }

    private fun MutableList<ImportDiffSection>.addSection(
        title: String,
        before: JsonObject,
        after: JsonObject,
        fields: List<ImportComparisonField>,
    ) {
        val differences = fields.mapNotNull { field ->
            val oldValue = before.stringOrNull(field.key)
            val newValue = after.stringOrNull(field.key)
            if (oldValue == newValue) null else ImportFieldDifference(field.label, oldValue, newValue)
        }
        if (differences.isNotEmpty()) add(ImportDiffSection(title, differences))
    }

    private fun MutableList<ImportDiffSection>.addAttributeSection(before: JsonObject, after: JsonObject) {
        val beforeAttributes = before["attributes"]?.jsonObject ?: JsonObject(emptyMap())
        val afterAttributes = after["attributes"]?.jsonObject ?: JsonObject(emptyMap())
        val fields = (beforeAttributes.keys + afterAttributes.keys)
            .sorted()
            .map { key -> ImportComparisonField(key, ATTRIBUTE_LABELS[key] ?: key) }
        val differences = fields.mapNotNull { field ->
            val oldValue = beforeAttributes.stringOrNull(field.key)
            val newValue = afterAttributes.stringOrNull(field.key)
            if (oldValue == newValue) null else ImportFieldDifference(field.label, oldValue, newValue)
        }
        if (differences.isNotEmpty()) add(ImportDiffSection("扩展字段", differences))
    }

    private fun readStats(connection: Connection, batchId: Long): ImportBatchStats = JooqConfiguration.dsl(connection).select(
        DSL.field("COUNT(*) FILTER (WHERE planned_action = 'CREATE')", Int::class.java).`as`("new_rows"),
        DSL.field("COUNT(*) FILTER (WHERE planned_action = 'UPDATE')", Int::class.java).`as`("update_rows"),
        DSL.field("COUNT(*) FILTER (WHERE planned_action = 'REACTIVATE')", Int::class.java).`as`("reactivate_rows"),
        DSL.field("COUNT(*) FILTER (WHERE planned_action = 'DEACTIVATE')", Int::class.java).`as`("deactivate_rows"),
        DSL.field("COUNT(*) FILTER (WHERE planned_action = 'SKIP')", Int::class.java).`as`("duplicate_rows"),
        DSL.field("COUNT(*) FILTER (WHERE result_status = 'ERROR')", Int::class.java).`as`("error_rows"),
        DSL.field("COUNT(*) FILTER (WHERE warning_message IS NOT NULL)", Int::class.java).`as`("warning_rows"),
        DSL.field("COUNT(*) FILTER (WHERE resolution = 'PUBLISH' AND result_status IN ('VALID', 'DUPLICATE', 'PUBLISHED'))", Int::class.java).`as`("publishable_rows"),
        DSL.field("COUNT(*) FILTER (WHERE resolution = 'PENDING')", Int::class.java).`as`("pending_review_rows"),
        DSL.field("COUNT(*)", Int::class.java).`as`("total_rows"),
    ).from(IMPORT_ROWS).where(DSL.field("import_batch_id").eq(batchId)).fetchOne()?.let { record ->
        ImportBatchStats(
            totalRows = record.get("total_rows", Int::class.java) ?: 0,
            newRows = record.get("new_rows", Int::class.java) ?: 0,
            updateRows = record.get("update_rows", Int::class.java) ?: 0,
            reactivateRows = record.get("reactivate_rows", Int::class.java) ?: 0,
            deactivateRows = record.get("deactivate_rows", Int::class.java) ?: 0,
            duplicateRows = record.get("duplicate_rows", Int::class.java) ?: 0,
            errorRows = record.get("error_rows", Int::class.java) ?: 0,
            warningRows = record.get("warning_rows", Int::class.java) ?: 0,
            publishableRows = record.get("publishable_rows", Int::class.java) ?: 0,
            pendingReviewRows = record.get("pending_review_rows", Int::class.java) ?: 0,
        )
    } ?: ImportBatchStats.empty()

    private fun publishableRows(connection: Connection, batchId: Long): List<StoredImportRow> =
        JooqConfiguration.dsl(connection).select(
            DSL.field("id", Long::class.java),
            DSL.field("result_status", String::class.java),
            DSL.field("planned_action", String::class.java),
            DSL.field("resolution", String::class.java),
            DSL.field("parsed_values::text", String::class.java),
        ).from(IMPORT_ROWS)
            .where(DSL.field("import_batch_id").eq(batchId))
            .and(DSL.field("resolution").eq("PUBLISH"))
            .orderBy(DSL.field("id"))
            .forUpdate()
            .fetch { record ->
                val status = ImportResultStatus.valueOf(record.get(1, String::class.java))
                if (status !in setOf(ImportResultStatus.VALID, ImportResultStatus.DUPLICATE)) {
                    throw ImportWorkflowConflictException("IMPORT_ROW_NOT_PUBLISHABLE", "导入行状态不允许发布")
                }
                StoredImportRow(
                    id = record.get(0, Long::class.java),
                    resultStatus = status,
                    plannedAction = ImportPlannedAction.valueOf(record.get(2, String::class.java)),
                    resolution = ImportResolution.valueOf(record.get(3, String::class.java)),
                    vehicle = ParsedVehicle.fromJson(record.get(4, String::class.java)),
                )
            }

    private fun publishCreate(connection: Connection, batchId: Long, row: StoredImportRow, actorId: Long): Long {
        val vehicle = ensureVehiclePublishable(row.vehicle)
        val existing = findVehicleForUpdate(connection, vehicle.normalizedPlate!!, expectedStatus = null)
        if (existing != null) {
            if (existing.hasSameContent(vehicle) &&
                (existing.status == "ACTIVE" || isProtectedVehicleStatus(existing.status))
            ) {
                insertEffect(
                    connection,
                    batchId,
                    row.id,
                    existing.id,
                    "UPDATED",
                    existing.version,
                    existing.toVehicleSnapshot(),
                    existing.residentProfile?.toJson(),
                    existing.longTermProfile?.toJson(),
                )
                return existing.id
            }
            throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "正式数据已变更，请重新上传并预览")
        }
        val vehicleId = insertVehicle(connection, vehicle, batchId, actorId)
        replaceProfile(connection, vehicleId, vehicle, actorId)
        insertEffect(connection, batchId, row.id, vehicleId, "CREATED", 0, null, null, null)
        return vehicleId
    }

    private fun publishUpdate(connection: Connection, batchId: Long, row: StoredImportRow, actorId: Long): Long {
        val vehicle = ensureVehiclePublishable(row.vehicle)
        val previous = vehicle.sourceVehicleId?.let { findVehicleForUpdate(connection, vehicle.normalizedPlate!!, it, expectedStatus = null) }
            ?: throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "正式数据已变更，请重新上传并预览")
        if (previous.version != vehicle.sourceVehicleVersion) {
            if (previous.hasSameContent(vehicle)) {
                insertEffect(
                    connection,
                    batchId,
                    row.id,
                    previous.id,
                    "UPDATED",
                    previous.version,
                    previous.toVehicleSnapshot(),
                    previous.residentProfile?.toJson(),
                    previous.longTermProfile?.toJson(),
                )
                return previous.id
            }
            throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "导入预览后正式数据已被其他管理员或其他导入批次修改，请重新预览")
        }
        updateVehicle(connection, previous.id, vehicle, actorId)
        replaceProfile(connection, previous.id, vehicle, actorId)
        insertEffect(
            connection,
            batchId,
            row.id,
            previous.id,
            "UPDATED",
            previous.version + 1,
            previous.toVehicleSnapshot(),
            previous.residentProfile?.toJson(),
            previous.longTermProfile?.toJson(),
        )
        return previous.id
    }

    private fun publishDeactivate(connection: Connection, batchId: Long, row: StoredImportRow, actorId: Long): Long {
        val vehicle = row.vehicle
        val normalizedPlate = vehicle.normalizedPlate
            ?: throw ImportWorkflowConflictException("IMPORT_ROW_INVALID", "待失效记录缺少车牌号")
        val previous = vehicle.sourceVehicleId?.let { findVehicleForUpdate(connection, normalizedPlate, it) }
            ?: throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "正式数据已变更，请重新上传并预览")
        if (previous.version != vehicle.sourceVehicleVersion) {
            throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "正式数据已变更，请重新上传并预览")
        }
        val changed = JooqConfiguration.dsl(connection).update(VEHICLES)
            .set(DSL.field("status", String::class.java), "INACTIVE")
            .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).add(1))
            .set(DSL.field("updated_by", Long::class.java), actorId)
            .where(DSL.field("id").eq(previous.id))
            .and(DSL.field("version").eq(previous.version))
            .execute()
        if (changed != 1) throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "正式数据已变更，请重新上传并预览")
        insertEffect(
            connection,
            batchId,
            row.id,
            previous.id,
            "DEACTIVATED",
            previous.version + 1,
            previous.toVehicleSnapshot(),
            previous.residentProfile?.toJson(),
            previous.longTermProfile?.toJson(),
        )
        return previous.id
    }

    private fun publishReactivate(connection: Connection, batchId: Long, row: StoredImportRow, actorId: Long): Long {
        val vehicle = ensureVehiclePublishable(row.vehicle)
        val previous = vehicle.sourceVehicleId?.let {
            findVehicleForUpdate(connection, vehicle.normalizedPlate!!, it, expectedStatus = null)
        } ?: throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "正式数据已变更，请重新上传并预览")
        if (previous.status == "ACTIVE") {
            if (!previous.hasSameContent(vehicle)) {
                throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "导入预览后正式数据已被其他管理员或其他导入批次修改，请重新预览")
            }
            insertEffect(
                connection,
                batchId,
                row.id,
                previous.id,
                "UPDATED",
                previous.version,
                previous.toVehicleSnapshot(),
                previous.residentProfile?.toJson(),
                previous.longTermProfile?.toJson(),
            )
            return previous.id
        }
        if (previous.status != "INACTIVE" || !previous.hasSameContent(vehicle)) {
            throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "导入预览后正式数据已被其他管理员或其他导入批次修改，请重新预览")
        }
        if (findVehicleForUpdate(connection, vehicle.normalizedPlate!!, expectedStatus = "ACTIVE") != null) {
            throw ImportWorkflowConflictException("IMPORT_SOURCE_CHANGED", "该车牌已有有效档案，请重新上传并预览")
        }
        updateVehicle(connection, previous.id, vehicle, actorId, status = "ACTIVE")
        replaceProfile(connection, previous.id, vehicle, actorId)
        insertEffect(
            connection,
            batchId,
            row.id,
            previous.id,
            "REACTIVATED",
            previous.version + 1,
            previous.toVehicleSnapshot(),
            previous.residentProfile?.toJson(),
            previous.longTermProfile?.toJson(),
        )
        return previous.id
    }

    private fun insertVehicle(connection: Connection, vehicle: ParsedVehicle, batchId: Long, actorId: Long): Long =
        JooqConfiguration.dsl(connection).insertInto(VEHICLES)
            .set(DSL.field("plate_number", String::class.java), vehicle.originalPlate)
            .set(DSL.field("normalized_plate", String::class.java), vehicle.normalizedPlate)
            .set(DSL.field("category", String::class.java), vehicle.category!!.name)
            .set(DSL.field("vehicle_type", String::class.java), vehicle.vehicleType)
            .set(DSL.field("status", String::class.java), "ACTIVE")
            .set(DSL.field("import_batch_id", Long::class.java), batchId)
            .set(JSONB_COLUMN("attributes"), jsonb(Json.encodeToString(vehicle.attributes)))
            .set(DSL.field("created_by", Long::class.java), actorId)
            .set(DSL.field("updated_by", Long::class.java), actorId)
            .returning(DSL.field("id"))
            .fetchOne(0, Long::class.java)!!

    private fun updateVehicle(
        connection: Connection,
        vehicleId: Long,
        vehicle: ParsedVehicle,
        actorId: Long,
        status: String? = null,
    ) {
        val update = JooqConfiguration.dsl(connection).update(VEHICLES)
            .set(DSL.field("plate_number", String::class.java), vehicle.originalPlate)
            .set(DSL.field("normalized_plate", String::class.java), vehicle.normalizedPlate)
            .set(DSL.field("category", String::class.java), vehicle.category!!.name)
            .set(DSL.field("vehicle_type", String::class.java), vehicle.vehicleType)
            .set(JSONB_COLUMN("attributes"), jsonb(Json.encodeToString(vehicle.attributes)))
            .set(DSL.field("updated_by", Long::class.java), actorId)
        if (status != null) update.set(DSL.field("status", String::class.java), status)
        update.set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).add(1))
            .where(DSL.field("id").eq(vehicleId))
            .execute()
    }

    private fun replaceProfile(connection: Connection, vehicleId: Long, vehicle: ParsedVehicle, actorId: Long) {
        JooqConfiguration.dsl(connection).deleteFrom(RESIDENT_PROFILES).where(DSL.field("vehicle_id").eq(vehicleId)).execute()
        JooqConfiguration.dsl(connection).deleteFrom(LONG_TERM_PROFILES).where(DSL.field("vehicle_id").eq(vehicleId)).execute()
        if (vehicle.category == ImportCategory.RESIDENT) insertResidentProfile(connection, vehicleId, vehicle, actorId)
        else insertLongTermProfile(connection, vehicleId, vehicle, actorId)
    }

    private fun insertResidentProfile(
        connection: Connection,
        vehicleId: Long,
        vehicle: ParsedVehicle,
        actorId: Long,
        version: Int = 0,
    ) {
        JooqConfiguration.dsl(connection).insertInto(RESIDENT_PROFILES)
            .set(DSL.field("vehicle_id", Long::class.java), vehicleId)
            .set(DSL.field("owner_name", String::class.java), vehicle.ownerName)
            .set(DSL.field("identity_card_number", String::class.java), vehicle.identityCardNumber)
            .set(DSL.field("contact_phone", String::class.java), vehicle.contactPhone)
            .set(DSL.field("remarks", String::class.java), vehicle.remarks)
            .set(DSL.field("version", Int::class.java), version)
            .set(DSL.field("created_by", Long::class.java), actorId)
            .set(DSL.field("updated_by", Long::class.java), actorId)
            .execute()
    }

    private fun insertLongTermProfile(
        connection: Connection,
        vehicleId: Long,
        vehicle: ParsedVehicle,
        actorId: Long,
        version: Int = 0,
    ) {
        JooqConfiguration.dsl(connection).insertInto(LONG_TERM_PROFILES)
            .set(DSL.field("vehicle_id", Long::class.java), vehicleId)
            .set(DSL.field("organization_name", String::class.java), vehicle.organizationName)
            .set(DSL.field("pass_holder", String::class.java), vehicle.passHolder)
            .set(DSL.field("passage_details", String::class.java), vehicle.passageDetails)
            .set(DSL.field("remarks", String::class.java), vehicle.remarks)
            .set(DSL.field("version", Int::class.java), version)
            .set(DSL.field("created_by", Long::class.java), actorId)
            .set(DSL.field("updated_by", Long::class.java), actorId)
            .execute()
    }

    private fun insertEffect(
        connection: Connection,
        batchId: Long,
        rowId: Long,
        vehicleId: Long,
        action: String,
        appliedVersion: Int,
        previousVehicle: JsonObject?,
        previousResident: JsonObject?,
        previousLongTerm: JsonObject?,
    ) {
        JooqConfiguration.dsl(connection).insertInto(IMPORT_EFFECTS)
            .set(DSL.field("import_batch_id", Long::class.java), batchId)
            .set(DSL.field("import_row_id", Long::class.java), rowId)
            .set(DSL.field("vehicle_id", Long::class.java), vehicleId)
            .set(DSL.field("action", String::class.java), action)
            .set(DSL.field("applied_version", Int::class.java), appliedVersion)
            .set(JSONB_COLUMN("previous_vehicle"), jsonb(previousVehicle?.let { Json.encodeToString(it) }))
            .set(JSONB_COLUMN("previous_resident_profile"), jsonb(previousResident?.let { Json.encodeToString(it) }))
            .set(JSONB_COLUMN("previous_long_term_profile"), jsonb(previousLongTerm?.let { Json.encodeToString(it) }))
            .execute()
    }

    private fun findExistingVehicles(connection: Connection, plates: List<String>): Map<String, List<ExistingVehicle>> {
        if (plates.isEmpty()) return emptyMap()
        val dsl = JooqConfiguration.dsl(connection)
        val rows = existingVehicleQuery(dsl).where(DSL.field("v.normalized_plate").`in`(plates))
            .orderBy(
                DSL.field("v.normalized_plate"),
                DSL.field("CASE v.status WHEN 'ACTIVE' THEN 0 ELSE 1 END"),
                DSL.field("v.id"),
            ).fetch()
        return rows.map { it.toExistingVehicle() }.groupBy(ExistingVehicle::normalizedPlate)
    }

    private fun findActiveVehiclesMissingFromImport(
        connection: Connection,
        categories: Set<ImportCategory>,
        presentPlates: Set<String>,
    ): List<ExistingVehicle> {
        if (categories.isEmpty()) return emptyList()
        val dsl = JooqConfiguration.dsl(connection)
        val query = existingVehicleQuery(dsl).where(DSL.field("v.status").eq("ACTIVE"))
            .and(DSL.field("v.category").`in`(categories.sortedBy(ImportCategory::name).map(ImportCategory::name)))
        if (presentPlates.isNotEmpty()) query.and(DSL.field("v.normalized_plate").notIn(presentPlates.sorted()))
        return query.orderBy(DSL.field("v.category"), DSL.field("v.normalized_plate"), DSL.field("v.id"))
            .fetch().map { it.toExistingVehicle() }
    }

    private fun existingVehicleQuery(dsl: org.jooq.DSLContext): org.jooq.SelectJoinStep<*> = dsl.select(
        DSL.field("v.id", Long::class.java),
        DSL.field("v.plate_number", String::class.java),
        DSL.field("v.normalized_plate", String::class.java),
        DSL.field("v.category", String::class.java),
        DSL.field("v.vehicle_type", String::class.java),
        DSL.field("v.status", String::class.java),
        DSL.field("v.import_batch_id", Long::class.java),
        DSL.field("v.attributes::text", String::class.java),
        DSL.field("v.version", Int::class.java),
        DSL.field("rp.id", Long::class.java).`as`("resident_profile_id"),
        DSL.field("rp.owner_name", String::class.java),
        DSL.field("rp.identity_card_number", String::class.java),
        DSL.field("rp.contact_phone", String::class.java),
        DSL.field("rp.remarks", String::class.java).`as`("resident_remarks"),
        DSL.field("rp.version", Int::class.java).`as`("resident_version"),
        DSL.field("lp.id", Long::class.java).`as`("long_term_profile_id"),
        DSL.field("lp.organization_name", String::class.java),
        DSL.field("lp.pass_holder", String::class.java),
        DSL.field("lp.passage_details", String::class.java),
        DSL.field("lp.remarks", String::class.java).`as`("long_term_remarks"),
        DSL.field("lp.version", Int::class.java).`as`("long_term_version"),
    ).from(VEHICLES.`as`("v"))
        .leftJoin(RESIDENT_PROFILES.`as`("rp")).on(DSL.field("rp.vehicle_id").eq(DSL.field("v.id")))
        .leftJoin(LONG_TERM_PROFILES.`as`("lp")).on(DSL.field("lp.vehicle_id").eq(DSL.field("v.id")))

    private fun findVehicleForUpdate(
        connection: Connection,
        normalizedPlate: String,
        expectedId: Long? = null,
        expectedStatus: String? = "ACTIVE",
    ): ExistingVehicle? {
        val dsl = JooqConfiguration.dsl(connection)
        val lockedIds = dsl.select(DSL.field("v.id", Long::class.java))
            .from(VEHICLES.`as`("v"))
            .where(DSL.field("v.normalized_plate").eq(normalizedPlate))
            .let { query ->
                if (expectedId != null) query.and(DSL.field("v.id").eq(expectedId)) else query
            }
            .let { query ->
                if (expectedStatus != null) query.and(DSL.field("v.status").eq(expectedStatus)) else query
            }
            .orderBy(
                DSL.field("CASE v.status WHEN 'ACTIVE' THEN 0 WHEN 'BLACKLISTED' THEN 1 WHEN 'STRICT_CHECK' THEN 2 WHEN 'INACTIVE' THEN 3 ELSE 4 END"),
                DSL.field("v.id"),
            ).limit(1).forUpdate().fetch(0, Long::class.java)
        val vehicleId = lockedIds.firstOrNull() ?: return null
        return existingVehicleQuery(dsl).where(DSL.field("v.id").eq(vehicleId)).fetchOne()?.toExistingVehicle()
    }

    private fun lockBatch(connection: Connection, batchId: Long): BatchRecord =
        JooqConfiguration.dsl(connection).select(
            DSL.field("id", Long::class.java),
            DSL.field("source_file_name", String::class.java),
            DSL.field("status", String::class.java),
            DSL.field("created_at", java.sql.Timestamp::class.java),
            DSL.field("published_at", java.sql.Timestamp::class.java),
            DSL.field("rollback_at", java.sql.Timestamp::class.java),
        ).from(IMPORT_BATCHES).where(DSL.field("id").eq(batchId)).forUpdate().fetchOne()
            ?.toBatchRecord() ?: throw ImportBatchNotFoundException()

    private fun findBatch(connection: Connection, batchId: Long): BatchRecord? =
        JooqConfiguration.dsl(connection).select(
            DSL.field("id", Long::class.java),
            DSL.field("source_file_name", String::class.java),
            DSL.field("status", String::class.java),
            DSL.field("created_at", java.sql.Timestamp::class.java),
            DSL.field("published_at", java.sql.Timestamp::class.java),
            DSL.field("rollback_at", java.sql.Timestamp::class.java),
        ).from(IMPORT_BATCHES).where(DSL.field("id").eq(batchId)).fetchOne()?.toBatchRecord()

    private fun lockRow(connection: Connection, batchId: Long, rowId: Long): StoredImportRow =
        JooqConfiguration.dsl(connection).select(
            DSL.field("id", Long::class.java),
            DSL.field("result_status", String::class.java),
            DSL.field("planned_action", String::class.java),
            DSL.field("resolution", String::class.java),
            DSL.field("parsed_values::text", String::class.java),
        ).from(IMPORT_ROWS)
            .where(DSL.field("import_batch_id").eq(batchId))
            .and(DSL.field("id").eq(rowId))
            .forUpdate()
            .fetchOne()
            ?.let { record ->
                StoredImportRow(
                    id = record.get(0, Long::class.java),
                    resultStatus = ImportResultStatus.valueOf(record.get(1, String::class.java)),
                    plannedAction = ImportPlannedAction.valueOf(record.get(2, String::class.java)),
                    resolution = ImportResolution.valueOf(record.get(3, String::class.java)),
                    vehicle = ParsedVehicle.fromJson(record.get(4, String::class.java)),
                )
            } ?: throw ImportWorkflowConflictException("IMPORT_ROW_NOT_FOUND", "导入行不存在")

    private fun validateResolution(row: StoredImportRow, resolution: ImportResolution) {
        if (resolution !in setOf(ImportResolution.PUBLISH, ImportResolution.SKIP)) {
            throw ImportWorkflowConflictException("IMPORT_RESOLUTION_INVALID", "导入行只能设置为发布或跳过")
        }
        if (row.resultStatus == ImportResultStatus.ERROR && resolution == ImportResolution.PUBLISH) {
            throw ImportWorkflowConflictException("IMPORT_RESOLUTION_INVALID", "异常行不能发布")
        }
        if (row.plannedAction in setOf(ImportPlannedAction.SKIP, ImportPlannedAction.NONE) && resolution == ImportResolution.PUBLISH) {
            throw ImportWorkflowConflictException("IMPORT_RESOLUTION_INVALID", "重复或异常行不能发布")
        }
    }

    private fun loadEffectsForRollback(connection: Connection, batchId: Long): List<ImportEffect> =
        JooqConfiguration.dsl(connection).select(
            DSL.field("import_row_id", Long::class.java),
            DSL.field("vehicle_id", Long::class.java),
            DSL.field("action", String::class.java),
            DSL.field("applied_version", Int::class.java),
            DSL.field("previous_vehicle::text", String::class.java),
            DSL.field("previous_resident_profile::text", String::class.java),
            DSL.field("previous_long_term_profile::text", String::class.java),
        ).from(IMPORT_EFFECTS)
            .where(DSL.field("import_batch_id").eq(batchId))
            .orderBy(DSL.field("id").desc())
            .forUpdate()
            .fetch { record ->
                ImportEffect(
                    importRowId = record.get(0, Long::class.java),
                    vehicleId = record.get(1, Long::class.java),
                    action = record.get(2, String::class.java),
                    appliedVersion = record.get(3, Int::class.java),
                    previousVehicle = record.get(4, String::class.java),
                    previousResident = record.get(5, String::class.java),
                    previousLongTerm = record.get(6, String::class.java),
                )
            }

    private fun clearRollbackEffects(connection: Connection, batchId: Long) {
        JooqConfiguration.dsl(connection).deleteFrom(IMPORT_EFFECTS)
            .where(DSL.field("import_batch_id").eq(batchId)).execute()
    }

    private fun restoreBatchForRepublish(connection: Connection, batchId: Long, actorId: Long) {
        JooqConfiguration.dsl(connection).update(IMPORT_BATCHES)
            .set(DSL.field("status", String::class.java), "VALIDATED")
            .setNull(DSL.field("published_at", java.sql.Timestamp::class.java))
            .setNull(DSL.field("published_by", Long::class.java))
            .setNull(DSL.field("rollback_at", java.sql.Timestamp::class.java))
            .setNull(DSL.field("rollback_by", Long::class.java))
            .set(DSL.field("updated_by", Long::class.java), actorId)
            .set(DSL.field("version", Int::class.java), DSL.field("version", Int::class.java).add(1))
            .where(DSL.field("id").eq(batchId))
            .execute()
    }

    private fun validateRollbackEffect(connection: Connection, batchId: Long, effect: ImportEffect) {
        val record = JooqConfiguration.dsl(connection).select(
            DSL.field("version", Int::class.java), DSL.field("import_batch_id", Long::class.java),
        ).from(VEHICLES).where(DSL.field("id").eq(effect.vehicleId)).forUpdate().fetchOne()
            ?: throw ImportWorkflowConflictException("IMPORT_ROLLBACK_CONFLICT", "导入后的车辆已不存在，无法安全回滚")
        if (record.get(0, Int::class.java) != effect.appliedVersion) {
            throw ImportWorkflowConflictException("IMPORT_ROLLBACK_CONFLICT", "导入后车辆已被修改，无法安全回滚")
        }
        val sourceBatchId = record.get(1, Long::class.java)
        if (effect.action == "CREATED" && sourceBatchId != batchId) {
            throw ImportWorkflowConflictException("IMPORT_ROLLBACK_CONFLICT", "车辆已被其他数据批次接管，无法安全回滚")
        }
    }

    private fun rollbackEffect(connection: Connection, effect: ImportEffect, actorId: Long) {
        if (effect.action == "CREATED") {
            resetPublishedRow(connection, effect.importRowId, "VALID", actorId)
            JooqConfiguration.dsl(connection).deleteFrom(VEHICLES)
                .where(DSL.field("id").eq(effect.vehicleId)).execute()
            return
        }
        restoreUpdatedVehicle(connection, effect, actorId)
        resetPublishedRow(connection, effect.importRowId, "DUPLICATE", actorId)
    }

    private fun resetPublishedRow(connection: Connection, rowId: Long, resultStatus: String, actorId: Long) {
        JooqConfiguration.dsl(connection).update(IMPORT_ROWS)
            .setNull(DSL.field("published_vehicle_id", Long::class.java))
            .setNull(DSL.field("vehicle_id", Long::class.java))
            .set(DSL.field("result_status", String::class.java), resultStatus)
            .set(DSL.field("updated_by", Long::class.java), actorId)
            .where(DSL.field("id").eq(rowId))
            .execute()
    }

    private fun restoreUpdatedVehicle(connection: Connection, effect: ImportEffect, actorId: Long) {
        val vehicle = effect.previousVehicle?.let { Json.parseToJsonElement(it).jsonObject }
            ?: throw ImportWorkflowConflictException("IMPORT_ROLLBACK_CONFLICT", "缺少更新前车辆快照")
        JooqConfiguration.dsl(connection).update(VEHICLES)
            .set(DSL.field("plate_number", String::class.java), vehicle.stringOrNull("plateNumber"))
            .set(DSL.field("normalized_plate", String::class.java), vehicle.stringOrNull("normalizedPlate"))
            .set(DSL.field("category", String::class.java), vehicle.stringOrNull("category"))
            .set(DSL.field("vehicle_type", String::class.java), vehicle.stringOrNull("vehicleType"))
            .set(DSL.field("status", String::class.java), vehicle.stringOrNull("status"))
            .set(DSL.field("import_batch_id", Long::class.java), vehicle.longOrNull("importBatchId"))
            .set(JSONB_COLUMN("attributes"), jsonb(Json.encodeToString(vehicle["attributes"]!!.jsonObject)))
            .set(DSL.field("version", Int::class.java), vehicle.intOrNull("version")!!)
            .set(DSL.field("updated_by", Long::class.java), actorId)
            .where(DSL.field("id").eq(effect.vehicleId))
            .execute()
        JooqConfiguration.dsl(connection).deleteFrom(RESIDENT_PROFILES).where(DSL.field("vehicle_id").eq(effect.vehicleId)).execute()
        JooqConfiguration.dsl(connection).deleteFrom(LONG_TERM_PROFILES).where(DSL.field("vehicle_id").eq(effect.vehicleId)).execute()
        effect.previousResident?.let { restoreResidentProfile(connection, effect.vehicleId, Json.parseToJsonElement(it).jsonObject, actorId) }
        effect.previousLongTerm?.let { restoreLongTermProfile(connection, effect.vehicleId, Json.parseToJsonElement(it).jsonObject, actorId) }
    }

    private fun restoreResidentProfile(connection: Connection, vehicleId: Long, profile: JsonObject, actorId: Long) {
        val vehicle = ParsedVehicle(
            originalPlate = null,
            normalizedPlate = null,
            category = ImportCategory.RESIDENT,
            vehicleType = null,
            ownerName = profile.stringOrNull("ownerName"),
            identityCardNumber = profile.stringOrNull("identityCardNumber"),
            contactPhone = profile.stringOrNull("contactPhone"),
            organizationName = null,
            passHolder = null,
            passageDetails = null,
            remarks = profile.stringOrNull("remarks"),
            attributes = JsonObject(emptyMap()),
        )
        insertResidentProfile(connection, vehicleId, vehicle, actorId, profile.intOrNull("version") ?: 0)
    }

    private fun restoreLongTermProfile(connection: Connection, vehicleId: Long, profile: JsonObject, actorId: Long) {
        val vehicle = ParsedVehicle(
            originalPlate = null,
            normalizedPlate = null,
            category = ImportCategory.SCENIC_UNIT,
            vehicleType = null,
            ownerName = null,
            identityCardNumber = null,
            contactPhone = null,
            organizationName = profile.stringOrNull("organizationName"),
            passHolder = profile.stringOrNull("passHolder"),
            passageDetails = profile.stringOrNull("passageDetails"),
            remarks = profile.stringOrNull("remarks"),
            attributes = JsonObject(emptyMap()),
        )
        insertLongTermProfile(connection, vehicleId, vehicle, actorId, profile.intOrNull("version") ?: 0)
    }

    private fun ensureStatus(batch: BatchRecord, expected: String) {
        if (batch.status != expected) {
            throw ImportWorkflowConflictException("IMPORT_BATCH_STATE_CONFLICT", "导入批次当前状态不允许该操作")
        }
    }

    private fun Record.toExistingVehicle(): ExistingVehicle = ExistingVehicle(
        id = get("id", Long::class.java)!!,
        plateNumber = get("plate_number", String::class.java)!!,
        normalizedPlate = get("normalized_plate", String::class.java)!!,
        category = ImportCategory.valueOf(get("category", String::class.java)!!),
        vehicleType = get("vehicle_type", String::class.java),
        status = get("status", String::class.java)!!,
        importBatchId = get("import_batch_id", Long::class.java),
        attributes = Json.parseToJsonElement(get("attributes", String::class.java)!!).jsonObject,
        version = get("version", Int::class.java)!!,
        residentProfile = if (get("resident_profile_id", Long::class.java) == null) null else ResidentProfileSnapshot(
            ownerName = get("owner_name", String::class.java),
            identityCardNumber = get("identity_card_number", String::class.java),
            contactPhone = get("contact_phone", String::class.java),
            remarks = get("resident_remarks", String::class.java),
            version = get("resident_version", Int::class.java) ?: 0,
        ),
        longTermProfile = if (get("long_term_profile_id", Long::class.java) == null) null else LongTermProfileSnapshot(
            organizationName = get("organization_name", String::class.java),
            passHolder = get("pass_holder", String::class.java),
            passageDetails = get("passage_details", String::class.java),
            remarks = get("long_term_remarks", String::class.java),
            version = get("long_term_version", Int::class.java) ?: 0,
        ),
    )

    private fun Record.toBatchRecord(): BatchRecord = BatchRecord(
        id = get("id", Long::class.java)!!,
        sourceFileName = get("source_file_name", String::class.java)!!,
        status = get("status", String::class.java)!!,
        createdAt = get("created_at", java.sql.Timestamp::class.java)?.toInstant()?.toString(),
        publishedAt = get("published_at", java.sql.Timestamp::class.java)?.toInstant()?.toString(),
        rollbackAt = get("rollback_at", java.sql.Timestamp::class.java)?.toInstant()?.toString(),
    )

    private fun Record.toRowView(offset: Int = 0): ImportRowView {
        val vehicle = ParsedVehicle.fromJson(get(offset + 4, String::class.java))
        return ImportRowView(
            id = get(offset, Long::class.java)!!,
            sourceSheetName = get(offset + 1, String::class.java)!!,
            sourceRowNumber = get(offset + 2, Int::class.java)!!,
            sourceItemIndex = get(offset + 3, Int::class.java)!!,
            plateNumber = vehicle.originalPlate,
            normalizedPlate = vehicle.normalizedPlate,
            category = vehicle.category?.name,
            primarySubject = if (vehicle.category == ImportCategory.RESIDENT) vehicle.ownerName else vehicle.organizationName,
            resultStatus = get(offset + 5, String::class.java)!!,
            plannedAction = get(offset + 6, String::class.java)!!,
            resolution = get(offset + 7, String::class.java)!!,
            errorMessage = get(offset + 8, String::class.java),
            warningMessage = get(offset + 9, String::class.java),
        )
    }

    private fun ParsedImportRow.toView(id: Long): ImportRowView = ImportRowView(
        id = id,
        sourceSheetName = sourceSheetName,
        sourceRowNumber = sourceRowNumber,
        sourceItemIndex = sourceItemIndex,
        plateNumber = vehicle.originalPlate,
        normalizedPlate = vehicle.normalizedPlate,
        category = vehicle.category?.name,
        primarySubject = if (vehicle.category == ImportCategory.RESIDENT) vehicle.ownerName else vehicle.organizationName,
        resultStatus = resultStatus.name,
        plannedAction = plannedAction.name,
        resolution = resolution.name,
        errorMessage = errorMessage,
        warningMessage = warningMessage,
    )

    private fun BatchRecord.toView(
        stats: ImportBatchStats,
        rows: List<ImportRowView>,
        rowTotal: Int,
    ): ImportBatchView = ImportBatchView(
        id = id,
        sourceFileName = sourceFileName,
        status = status,
        stats = stats,
        createdAt = createdAt,
        publishedAt = publishedAt,
        rollbackAt = rollbackAt,
        rowTotal = rowTotal,
        rows = rows,
    )

    private fun List<ParsedImportRow>.toStats(): ImportBatchStats = ImportBatchStats(
        totalRows = size,
        newRows = count { it.plannedAction == ImportPlannedAction.CREATE },
        updateRows = count { it.plannedAction == ImportPlannedAction.UPDATE },
        reactivateRows = count { it.plannedAction == ImportPlannedAction.REACTIVATE },
        deactivateRows = count { it.plannedAction == ImportPlannedAction.DEACTIVATE },
        duplicateRows = count { it.plannedAction == ImportPlannedAction.SKIP },
        errorRows = count { it.resultStatus == ImportResultStatus.ERROR },
        warningRows = count { !it.warningMessage.isNullOrBlank() },
        publishableRows = count { it.resolution == ImportResolution.PUBLISH },
        pendingReviewRows = count { it.resolution == ImportResolution.PENDING },
    )

    private fun ExistingVehicle.hasSameContent(vehicle: ParsedVehicle): Boolean {
        if (plateNumber != vehicle.originalPlate || category != vehicle.category || vehicleType != vehicle.vehicleType || attributes != vehicle.attributes) return false
        return if (category == ImportCategory.RESIDENT) {
            residentProfile?.let {
                it.ownerName == vehicle.ownerName && it.identityCardNumber == vehicle.identityCardNumber &&
                    it.contactPhone == vehicle.contactPhone && it.remarks == vehicle.remarks
            } ?: false
        } else {
            longTermProfile?.let {
                it.organizationName == vehicle.organizationName && it.passHolder == vehicle.passHolder &&
                    it.passageDetails == vehicle.passageDetails && it.remarks == vehicle.remarks
            } ?: false
        }
    }

    private fun ExistingVehicle.toParsedVehicle(): ParsedVehicle = ParsedVehicle(
        originalPlate = plateNumber,
        normalizedPlate = normalizedPlate,
        category = category,
        vehicleType = vehicleType,
        ownerName = residentProfile?.ownerName,
        identityCardNumber = residentProfile?.identityCardNumber,
        contactPhone = residentProfile?.contactPhone,
        organizationName = longTermProfile?.organizationName,
        passHolder = longTermProfile?.passHolder,
        passageDetails = longTermProfile?.passageDetails,
        remarks = residentProfile?.remarks ?: longTermProfile?.remarks,
        attributes = attributes,
        sourceVehicleId = id,
        sourceVehicleVersion = version,
    )

    private fun ExistingVehicle.toComparisonValues(): JsonObject = buildJsonObject {
        put("plateNumber", JsonPrimitive(plateNumber))
        put("category", JsonPrimitive(category.name))
        putNullable("vehicleType", vehicleType)
        put("status", JsonPrimitive(status))
        putNullable("ownerName", residentProfile?.ownerName)
        putNullable("identityCardNumber", residentProfile?.identityCardNumber)
        putNullable("contactPhone", residentProfile?.contactPhone)
        putNullable("organizationName", longTermProfile?.organizationName)
        putNullable("passHolder", longTermProfile?.passHolder)
        putNullable("passageDetails", longTermProfile?.passageDetails)
        putNullable("remarks", residentProfile?.remarks ?: longTermProfile?.remarks)
        put("attributes", attributes)
    }

    private fun ParsedVehicle.toComparisonValues(status: String): JsonObject = buildJsonObject {
        putNullable("plateNumber", originalPlate)
        putNullable("category", category?.name)
        putNullable("vehicleType", vehicleType)
        put("status", JsonPrimitive(status))
        putNullable("ownerName", ownerName)
        putNullable("identityCardNumber", identityCardNumber)
        putNullable("contactPhone", contactPhone)
        putNullable("organizationName", organizationName)
        putNullable("passHolder", passHolder)
        putNullable("passageDetails", passageDetails)
        putNullable("remarks", remarks)
        put("attributes", attributes)
    }

    private fun ExistingVehicle.toVehicleSnapshot(): JsonObject = buildJsonObject {
        put("plateNumber", JsonPrimitive(plateNumber))
        put("normalizedPlate", JsonPrimitive(normalizedPlate))
        put("category", JsonPrimitive(category.name))
        putNullable("vehicleType", vehicleType)
        put("status", JsonPrimitive(status))
        putNullable("importBatchId", importBatchId)
        put("attributes", attributes)
        put("version", JsonPrimitive(version))
    }

    private fun ResidentProfileSnapshot.toJson(): JsonObject = buildJsonObject {
        putNullable("ownerName", ownerName)
        putNullable("identityCardNumber", identityCardNumber)
        putNullable("contactPhone", contactPhone)
        putNullable("remarks", remarks)
        put("version", JsonPrimitive(version))
    }

    private fun LongTermProfileSnapshot.toJson(): JsonObject = buildJsonObject {
        putNullable("organizationName", organizationName)
        putNullable("passHolder", passHolder)
        putNullable("passageDetails", passageDetails)
        putNullable("remarks", remarks)
        put("version", JsonPrimitive(version))
    }

    private fun <T> DataSource.inTransaction(block: (Connection) -> T): T =
        JooqConfiguration.transaction(this, block)

    private fun JSONB_COLUMN(name: String) = DSL.field(name, org.jooq.JSONB::class.java)
    private fun jsonb(value: String?) = value?.let { org.jooq.JSONB.valueOf(it) }

    private fun appendMessage(current: String?, addition: String): String = listOfNotNull(current, addition).joinToString("；")

    private fun sha256(value: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }

    private companion object {
        const val MAX_FILE_SIZE_BYTES = 10 * 1024 * 1024
        const val MAX_IMPORT_ROWS = 10_000
        const val MAX_PAGE_SIZE = 500
        const val INITIAL_PREVIEW_PAGE_SIZE = 200
        val VEHICLE_FIELDS = listOf(
            ImportComparisonField("plateNumber", "车牌号"),
            ImportComparisonField("category", "车辆类别"),
            ImportComparisonField("vehicleType", "车辆类型"),
        )
        val STATUS_FIELDS = listOf(ImportComparisonField("status", "档案状态"))
        val PROFILE_FIELDS = listOf(
            ImportComparisonField("ownerName", "所属人姓名"),
            ImportComparisonField("identityCardNumber", "身份证号"),
            ImportComparisonField("contactPhone", "联系方式"),
            ImportComparisonField("organizationName", "单位名称"),
            ImportComparisonField("passHolder", "通行人员"),
            ImportComparisonField("passageDetails", "通行说明"),
            ImportComparisonField("remarks", "备注"),
        )
        val ATTRIBUTE_LABELS = mapOf(
            "vehicleUse" to "车辆用途",
            "passageArea" to "通行区域",
            "position" to "职务",
            "brandModel" to "品牌型号",
            "approvedCapacity" to "核载人数",
            "plateColor" to "号牌颜色",
        )
    }
}

private data class ImportComparisonField(val key: String, val label: String)

internal data class ImportBatchView(
    val id: Long,
    val sourceFileName: String,
    val status: String,
    val stats: ImportBatchStats,
    val createdAt: String?,
    val publishedAt: String?,
    val rollbackAt: String?,
    val rowTotal: Int,
    val rows: List<ImportRowView>,
)

internal data class ImportBatchStats(
    val totalRows: Int,
    val newRows: Int,
    val updateRows: Int,
    val reactivateRows: Int,
    val deactivateRows: Int,
    val duplicateRows: Int,
    val errorRows: Int,
    val warningRows: Int,
    val publishableRows: Int,
    val pendingReviewRows: Int,
) {
    companion object {
        fun empty(): ImportBatchStats = ImportBatchStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    }
}

internal data class ImportRowView(
    val id: Long,
    val sourceSheetName: String,
    val sourceRowNumber: Int,
    val sourceItemIndex: Int,
    val plateNumber: String?,
    val normalizedPlate: String?,
    val category: String?,
    val primarySubject: String?,
    val resultStatus: String,
    val plannedAction: String,
    val resolution: String,
    val errorMessage: String?,
    val warningMessage: String?,
) {
    fun isReviewable(): Boolean = plannedAction in setOf(
        ImportPlannedAction.CREATE.name,
        ImportPlannedAction.UPDATE.name,
        ImportPlannedAction.DEACTIVATE.name,
        ImportPlannedAction.REACTIVATE.name,
    ) || resultStatus == ImportResultStatus.ERROR.name
}

internal data class ImportRowDetailView(
    val row: ImportRowView,
    val sections: List<ImportDiffSection>,
    val sourceValues: List<ImportSourceValue>,
)

internal data class ImportDiffSection(val title: String, val fields: List<ImportFieldDifference>)

internal data class ImportFieldDifference(val label: String, val before: String?, val after: String?)

internal data class ImportSourceValue(val label: String, val value: String)

internal enum class ImportRowFilter(val sqlCondition: String) {
    REVIEW("(planned_action IN ('CREATE', 'UPDATE', 'DEACTIVATE', 'REACTIVATE') OR result_status = 'ERROR')"),
    CREATE("planned_action = 'CREATE'"),
    UPDATE("planned_action = 'UPDATE'"),
    DEACTIVATE("planned_action = 'DEACTIVATE'"),
    REACTIVATE("planned_action = 'REACTIVATE'"),
    ERROR("result_status = 'ERROR'");

    fun jooqCondition(): org.jooq.Condition = when (this) {
        REVIEW -> DSL.field("planned_action").`in`("CREATE", "UPDATE", "DEACTIVATE", "REACTIVATE")
            .or(DSL.field("result_status").eq("ERROR"))
        CREATE -> DSL.field("planned_action").eq("CREATE")
        UPDATE -> DSL.field("planned_action").eq("UPDATE")
        DEACTIVATE -> DSL.field("planned_action").eq("DEACTIVATE")
        REACTIVATE -> DSL.field("planned_action").eq("REACTIVATE")
        ERROR -> DSL.field("result_status").eq("ERROR")
    }
}

internal data class ImportRowResolutionChange(val rowId: Long, val resolution: ImportResolution)

internal class ImportBatchNotFoundException : RuntimeException()

internal class ImportFileInvalidException(message: String) : RuntimeException(message)

internal class ImportWorkflowConflictException(val errorCode: String, message: String) : RuntimeException(message)

private data class BatchRecord(
    val id: Long,
    val sourceFileName: String,
    val status: String,
    val createdAt: String?,
    val publishedAt: String?,
    val rollbackAt: String?,
)

private data class StoredImportRow(
    val id: Long,
    val resultStatus: ImportResultStatus,
    val plannedAction: ImportPlannedAction,
    val resolution: ImportResolution,
    val vehicle: ParsedVehicle,
)

private data class ImportEffect(
    val importRowId: Long,
    val vehicleId: Long,
    val action: String,
    val appliedVersion: Int,
    val previousVehicle: String?,
    val previousResident: String?,
    val previousLongTerm: String?,
)
