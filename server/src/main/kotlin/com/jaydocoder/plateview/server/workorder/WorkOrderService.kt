package com.jaydocoder.plateview.server.workorder

import com.jaydocoder.plateview.server.auth.AuthorizationService
import com.jaydocoder.plateview.server.auth.PermissionCode
import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.jooq.tables.ClientAttachmentCacheStatus.CLIENT_ATTACHMENT_CACHE_STATUS
import com.jaydocoder.plateview.server.jooq.tables.ClientAttachmentCacheSummary.CLIENT_ATTACHMENT_CACHE_SUMMARY
import com.jaydocoder.plateview.server.jooq.tables.Users.USERS
import com.jaydocoder.plateview.server.jooq.tables.WechatAttachmentUploadTasks.WECHAT_ATTACHMENT_UPLOAD_TASKS
import com.jaydocoder.plateview.server.jooq.tables.WechatMessageCatalogChanges.WECHAT_MESSAGE_CATALOG_CHANGES
import com.jaydocoder.plateview.server.jooq.tables.WechatMessages.WECHAT_MESSAGES
import com.jaydocoder.plateview.server.jooq.tables.WechatPassageSenders.WECHAT_PASSAGE_SENDERS
import com.jaydocoder.plateview.server.jooq.tables.WechatSources.WECHAT_SOURCES
import com.jaydocoder.plateview.server.jooq.tables.WechatSyncBatches.WECHAT_SYNC_BATCHES
import com.jaydocoder.plateview.server.jooq.tables.WechatSyncRuns.WECHAT_SYNC_RUNS
import com.jaydocoder.plateview.server.jooq.tables.WechatSyncWatermarks.WECHAT_SYNC_WATERMARKS
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderAttachmentManifestState.WORK_ORDER_ATTACHMENT_MANIFEST_STATE
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderCatalogChanges.WORK_ORDER_CATALOG_CHANGES
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderCatalogState.WORK_ORDER_CATALOG_STATE
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderImages.WORK_ORDER_IMAGES
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderPeople.WORK_ORDER_PEOPLE
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderRecords.WORK_ORDER_RECORDS
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderVehicles.WORK_ORDER_VEHICLES
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource
import org.jooq.impl.DSL

internal class WorkOrderService(private val dataSource: DataSource) {
    fun hasAccess(userId: Long): Boolean = AuthorizationService(dataSource).hasPermission(userId, PermissionCode.WORKORDER_READ)

    fun ingest(batch: WorkOrderMessageBatch): WorkOrderIngestResult = transaction { connection ->
        requireKnownSource(batch.sourceKey, batch.sourceName)
        require((batch.batchId == null) == (batch.syncRunId == null)) { "批次标识和同步运行标识必须同时提供" }
        val batchId = batch.batchId?.let(UUID::fromString)
        val syncRunId = batch.syncRunId?.let(UUID::fromString)
        if (batchId != null) {
            connection.findSyncBatch(batchId)?.let { return@transaction it }
        }
        val sourceId = connection.upsertSourceReturning(batch.sourceKey, batch.sourceName)
        var inserted = 0
        var duplicate = 0
        batch.messages.forEach { message ->
            message.validate()
            val parsed = WorkOrderParser.parse(message.rawContent)
            val orderYear = parsed.orderNumber?.let { beijingOrderYear(message.sentAt) }
            val passageSenderEnabled = connection.isPassageSenderEnabled(message.senderUsername)
            val businessType = WorkOrderParser.classify(parsed, message.rawContent, passageSenderEnabled)
            val messageId = connection.insertMessage(sourceId, message, businessType, parsed.searchableText, parsed.orderNumber, orderYear)
            if (messageId == null) {
                connection.enrichMessageSender(sourceId, message)
                duplicate += 1
            } else {
                inserted += 1
                val revision = connection.nextCatalogRevision()
                JooqConfiguration.dsl(connection).update(WECHAT_MESSAGES)
                    .set(DSL.field("catalog_revision", Long::class.java), revision)
                    .where(DSL.field("id").eq(messageId))
                    .execute()
                if (businessType == "STRUCTURED_WORK_ORDER" || businessType == "ATTACHMENT_WORK_ORDER") {
                    val recordId = connection.insertWorkOrder(messageId, parsed, orderYear, revision)
                    connection.autoAssociatePendingImages(
                        messageId = messageId,
                        recordId = recordId,
                        sourceId = sourceId,
                        senderUsername = message.senderUsername,
                        sentAt = message.sentAt,
                    )
                    if (parsed.orderNumber != null && orderYear != null) {
                        connection.recomputeCanonicalGroup(sourceId, orderYear, parsed.orderNumber, revision)
                    }
                } else {
                    connection.autoAssociatePendingImages(
                        messageId = messageId,
                        recordId = null,
                        sourceId = sourceId,
                        senderUsername = message.senderUsername,
                        sentAt = message.sentAt,
                    )
                }
            }
        }
        val latest = batch.messages.maxOf { Timestamp.from(it.sentAt) }
        JooqConfiguration.dsl(connection)
            .update(WECHAT_SOURCES)
            .set(
                DSL.field("latest_message_at", Timestamp::class.java),
                DSL.greatest(
                    DSL.coalesce(DSL.field("latest_message_at", Timestamp::class.java), DSL.inline(latest)),
                    DSL.inline(latest),
                ),
            )
            .set(DSL.field("last_uploaded_at"), DSL.currentTimestamp())
            .set(DSL.field("collector_status"), "HEALTHY")
            .setNull(DSL.field("error_code"))
            .where(DSL.field("id").eq(sourceId))
            .execute()
        val last = batch.messages.maxWithOrNull(compareBy<WorkOrderIncomingMessage> { it.sentAt }.thenBy { it.localMessageId })
        val result = WorkOrderIngestResult(
            inserted = inserted,
            duplicate = duplicate,
            catalogVersion = connection.catalogRevision(),
            batchId = batch.batchId,
            acceptedThroughTimestamp = last?.sentAt?.epochSecond,
            acceptedThroughLocalMessageId = last?.localMessageId,
        )
        if (batchId != null && syncRunId != null && last != null) {
            connection.ensureSyncRun(syncRunId)
            connection.recordSyncBatch(batch, sourceId, batchId, syncRunId, inserted + duplicate, last)
        }
        result
    }

    fun updateHeartbeat(heartbeat: WorkOrderHeartbeat) {
        requireKnownSource(heartbeat.sourceKey, heartbeat.sourceName)
        transaction { connection ->
            val sourceId = connection.upsertSourceReturning(heartbeat.sourceKey, heartbeat.sourceName)
            val update = JooqConfiguration.dsl(connection).update(WECHAT_SOURCES)
                .set(DSL.field("collector_status", String::class.java), heartbeat.status)
                .set(DSL.field("last_heartbeat_at", Timestamp::class.java), DSL.field("CURRENT_TIMESTAMP", Timestamp::class.java))
                .set(DSL.field("backlog_count", Int::class.java), heartbeat.backlogCount.coerceAtLeast(0))
                .set(DSL.field("error_code", String::class.java), heartbeat.errorCode)
            if (heartbeat.latestMessageAt != null) update.set(DSL.field("latest_message_at", Timestamp::class.java), Timestamp.from(heartbeat.latestMessageAt))
            if (isSuccessfulWechatSyncHeartbeat(heartbeat.status, heartbeat.backlogCount, heartbeat.errorCode)) {
                update.set(DSL.field("last_successful_sync_at", Timestamp::class.java), DSL.field("CURRENT_TIMESTAMP", Timestamp::class.java))
            }
            update.where(DSL.field("id").eq(sourceId)).execute()
        }
    }

    fun reconcile(request: WechatReconcile): WechatReconcileResult = dataSource.connection.use { connection ->
        val sourceId = JooqConfiguration.dsl(connection).select(DSL.field("id", Long::class.java))
            .from(WECHAT_SOURCES).where(DSL.field("source_key").eq(request.sourceKey))
            .fetchOne(0, Long::class.java) ?: return@use WechatReconcileResult.empty(request.sourceKey)
        val stored = JooqConfiguration.dsl(connection).select(
            DSL.field("local_message_id", String::class.java), DSL.field("content_fingerprint", String::class.java),
        ).from(WECHAT_MESSAGES)
            .where(DSL.field("source_id").eq(sourceId))
            .and(DSL.field("sent_at").ge(Timestamp.from(request.from)))
            .and(DSL.field("sent_at").lt(Timestamp.from(request.to)))
            .orderBy(DSL.field("sent_at"), DSL.field("local_message_id"))
            .fetch().map { it.get(0, String::class.java)!! to it.get(1, String::class.java)!! }
        val storedIds = stored.map { it.first }.toSet()
        val localIds = request.localMessageIds.toSet()
        val digest = MessageDigest.getInstance("SHA-256").digest(
            stored.joinToString("\n") { "${it.first}\u0000${it.second}" }.toByteArray(StandardCharsets.UTF_8),
        ).joinToString("") { "%02x".format(it) }
        WechatReconcileResult(
            sourceKey = request.sourceKey,
            serverCount = stored.size,
            countMatch = stored.size == request.localCount,
            digestMatch = digest.equals(request.localDigest, ignoreCase = true),
            missingLocalMessageIds = (localIds - storedIds).sorted(),
            duplicateCandidates = emptyList(),
            missingAttachments = emptyList(),
            metadataOnlyAttachments = connection.queryMetadataOnlyAttachments(sourceId, request.from, request.to),
        )
    }

    fun search(keyword: String, limit: Int = DEFAULT_SEARCH_RESULT_LIMIT): List<WorkOrderRecord> {
        val normalized = WorkOrderParser.normalizeSearchText(keyword)
        if (normalized.isBlank()) return emptyList()
        return dataSource.connection.use { connection ->
            val safeLimit = limit.coerceIn(1, 50)
            val exactPlate = WorkOrderParser.extractPlateNumbers(keyword).singleOrNull()
                ?.takeIf { WorkOrderParser.normalizeSearchText(it) == normalized }
            val exactRecords = when {
                normalized.matches(WORK_ORDER_NUMBER_PATTERN) -> connection.searchExactOrder(normalized, safeLimit)
                exactPlate != null -> connection.searchExactPlate(exactPlate, safeLimit)
                else -> emptyList()
            }
            connection.hydrateRecords(
                exactRecords.ifEmpty { connection.searchByKeyword("%$normalized%", safeLimit) },
            )
        }
    }

    fun searchMessages(keyword: String, offset: Int = 0, limit: Int = DEFAULT_SEARCH_RESULT_LIMIT): WechatMessagePage {
        val normalized = WorkOrderParser.normalizeSearchText(keyword)
        if (normalized.isBlank()) return WechatMessagePage(emptyList(), null)
        val safeLimit = limit.coerceIn(1, 50)
        return dataSource.connection.use { connection ->
            val contains = "%$normalized%"
            val records = connection.searchMessages(normalized, contains, "$normalized%", safeLimit + 1, offset.coerceAtLeast(0))
                .map { record -> connection.readMessage(record, normalized, includeAttachments = false) }
            val pageRecords = connection.hydrateMessages(records.take(safeLimit))
            WechatMessagePage(pageRecords, (offset + safeLimit).takeIf { records.size > safeLimit })
        }
    }

    fun messageDetail(messageId: Long): WechatMessageRecord = dataSource.connection.use { connection ->
        val record = connection.messageRecordSelect()
            .where(DSL.field("m.id", Long::class.java).eq(messageId))
            .and(connection.messageVisibleCondition())
            .fetchOne() ?: throw WorkOrderNotFoundException()
        connection.readMessage(record, "")
    }

    fun passageSenders(): List<WechatPassageSender> = dataSource.connection.use { connection ->
        JooqConfiguration.dsl(connection).select(
            DSL.field("sender_username", String::class.java), DSL.field("original_display_name", String::class.java),
            DSL.field("display_alias", String::class.java), DSL.field("enabled", Boolean::class.java),
        ).from(WECHAT_PASSAGE_SENDERS)
            .orderBy(DSL.field("display_alias"), DSL.field("sender_username"))
            .fetch().map { WechatPassageSender(it.get(0, String::class.java)!!, it.get(1, String::class.java), it.get(2, String::class.java)!!, it.get(3, Boolean::class.java)!!) }
    }

    fun passageSenderCandidates(sourceKey: String, query: String, offset: Int, limit: Int): WechatPassageSenderCandidates {
        require(sourceKey in KNOWN_SOURCES) { "微信采集来源无效" }
        require(query.length <= 255 && offset in 0..1_000_000 && limit in 1..100) { "候选发送者查询参数无效" }
        return dataSource.connection.use { connection ->
            val messages = WECHAT_MESSAGES
            val account = messages.SENDER_USERNAME
            val name = DSL.coalesce(DSL.nullif(DSL.trim(messages.SENDER_GROUP_NICKNAME), ""),
                DSL.nullif(DSL.trim(messages.SENDER_DISPLAY), ""), account)
            val latest = DSL.select(account, name.`as`("display_name")).distinctOn(account)
                .from(messages).join(WECHAT_SOURCES).on(WECHAT_SOURCES.ID.eq(messages.SOURCE_ID))
                .where(WECHAT_SOURCES.SOURCE_KEY.eq(sourceKey)).and(DSL.trim(account).ne(""))
                .orderBy(account, messages.SENT_AT.desc(), messages.ID.desc()).asTable("latest")
            val username = latest.field(account)!!
            val display = latest.field("display_name", String::class.java)!!
            val needle = query.trim()
            val rows = JooqConfiguration.dsl(connection).select(username, display).from(latest)
                .where(username.containsIgnoreCase(needle).or(display.containsIgnoreCase(needle)))
                .orderBy(username).limit(limit + 1).offset(offset)
                .fetch { WechatPassageSenderCandidate(it.value1()!!, it.value2()!!) }
            WechatPassageSenderCandidates(rows.take(limit), rows.size > limit)
        }
    }

    fun deletePassageSender(senderUsername: String) {
        require(senderUsername.isNotBlank() && senderUsername.length <= 255) { "微信发送者标识无效" }
        val account = senderUsername.trim()
        transaction { connection ->
            val removed = JooqConfiguration.dsl(connection).deleteFrom(WECHAT_PASSAGE_SENDERS)
                .where(WECHAT_PASSAGE_SENDERS.SENDER_USERNAME.eq(account)).returning(WECHAT_PASSAGE_SENDERS.ENABLED).fetchOne()
            if (removed?.enabled == true) connection.refreshPassageSenderCatalog(account, false)
        }
    }

    fun savePassageSender(sender: WechatPassageSender) {
        require(sender.senderUsername.isNotBlank() && sender.senderUsername.length <= 255) { "微信发送者标识无效" }
        require(sender.displayAlias.isNotBlank() && sender.displayAlias.length <= 255) { "应用显示称呼无效" }
        transaction { connection ->
            val normalizedSenderUsername = sender.senderUsername.trim()
            val normalizedOriginalDisplayName = sender.originalDisplayName?.trim()
            val normalizedDisplayAlias = sender.displayAlias.trim()
            val previous = connection.passageSender(normalizedSenderUsername)
            JooqConfiguration.dsl(connection)
                .insertInto(WECHAT_PASSAGE_SENDERS)
                .columns(
                    DSL.field("sender_username"), DSL.field("original_display_name"),
                    DSL.field("display_alias"), DSL.field("enabled"), DSL.field("updated_at"),
                )
                .values(
                    normalizedSenderUsername, normalizedOriginalDisplayName,
                    normalizedDisplayAlias, sender.enabled, DSL.currentTimestamp(),
                )
                .onConflict(DSL.field("sender_username"))
                .doUpdate()
                .set(DSL.field("original_display_name"), normalizedOriginalDisplayName)
                .set(DSL.field("display_alias"), normalizedDisplayAlias)
                .set(DSL.field("enabled"), sender.enabled)
                .set(DSL.field("updated_at"), DSL.currentTimestamp())
                .execute()
            val visibleDataChanged = previous?.enabled != sender.enabled ||
                (sender.enabled && previous?.displayAlias != normalizedDisplayAlias)
            if (visibleDataChanged) {
                connection.refreshPassageSenderCatalog(normalizedSenderUsername, sender.enabled)
            }
        }
    }

    fun detail(recordId: Long): WorkOrderRecord = dataSource.connection.use { connection ->
        val record = connection.baseRecordSelect()
            .where(DSL.field("r.id", Long::class.java).eq(recordId))
            .fetchOne() ?: throw WorkOrderNotFoundException()
        connection.readRecord(record)
    }

    fun history(recordId: Long): List<WorkOrderRecord> = dataSource.connection.use { connection ->
        val current = detail(recordId)
        val orderNumber = current.orderNumber ?: return@use listOf(current)
        connection.baseRecordSelect()
            .where(DSL.field("r.order_number", String::class.java).eq(orderNumber))
            .and(DSL.field("r.order_year", Int::class.java).eq(current.orderYear))
            .and(DSL.field("s.source_key", String::class.java).eq(current.sourceKey))
            .orderBy(
                DSL.field("m.sent_at").desc(),
                DSL.field("m.local_message_id").desc(),
                DSL.field("r.id").desc(),
            )
            .fetch()
            .map { connection.readRecord(it) }
    }

    fun catalogVersion(): Long = dataSource.connection.use { connection -> connection.catalogRevision() }

    fun attachmentManifestRevision(workOrderAllowed: Boolean, messageAllowed: Boolean): Long = dataSource.connection.use { connection ->
        val revision = JooqConfiguration.dsl(connection).select(DSL.field("revision", Long::class.java))
            .from(WORK_ORDER_ATTACHMENT_MANIFEST_STATE).where(DSL.field("id").eq(1))
            .fetchOne(0, Long::class.java) ?: error("无法读取附件清单版本")
        revision * 4L + (if (workOrderAllowed) 2L else 0L) + (if (messageAllowed) 1L else 0L)
    }

    fun changes(afterVersion: Long, afterId: Long, requestedTargetRevision: Long?, limit: Int): WorkOrderChangePage = repeatableRead { connection ->
        val safeLimit = limit.coerceIn(1, 200)
        val currentRevision = connection.catalogRevision()
        val targetRevision = requestedTargetRevision ?: currentRevision
        require(targetRevision >= afterVersion.coerceAtLeast(0)) { "目标目录版本不能早于本地版本" }
        require(targetRevision <= currentRevision) { "目标目录版本不能高于服务器当前版本" }
        if (connection.fullSyncRequired("work_order_catalog_changes", afterVersion)) {
            return@repeatableRead WorkOrderChangePage(targetRevision, afterVersion, afterId, false, emptyList(), emptyList(), true)
        }
        val changes = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("revision", Long::class.java),
                DSL.field("entity_id", Long::class.java),
                DSL.field("operation", String::class.java),
            )
            .from(WORK_ORDER_CATALOG_CHANGES)
            .where(
                DSL.field("revision", Long::class.java).gt(afterVersion.coerceAtLeast(0))
                    .or(
                        DSL.field("revision", Long::class.java).eq(afterVersion.coerceAtLeast(0))
                            .and(DSL.field("entity_id", Long::class.java).gt(afterId.coerceAtLeast(0))),
                    ),
            )
            .and(DSL.field("revision", Long::class.java).le(targetRevision))
            .orderBy(DSL.field("revision"), DSL.field("entity_id"))
            .limit(safeLimit + 1)
            .fetch()
            .map { CatalogChange(it.value1()!!, it.value2()!!, it.value3()!!) }
        val pageChanges = changes.take(safeLimit)
        if (connection.hasCatalogConflictAfter("work_order_catalog_changes", targetRevision)) {
            throw WorkOrderCatalogVersionConflictException()
        }
        val recordsById = connection.recordsByIds(pageChanges.filter { it.operation == "UPSERT" }.map(CatalogChange::entityId))
        WorkOrderChangePage(
            catalogVersion = targetRevision,
            nextVersion = pageChanges.lastOrNull()?.revision ?: afterVersion,
            nextId = pageChanges.lastOrNull()?.entityId ?: afterId,
            hasMore = changes.size > safeLimit,
            records = pageChanges.mapNotNull { recordsById[it.entityId] },
            tombstones = pageChanges.filter { it.operation != "UPSERT" || recordsById[it.entityId] == null }
                .map { CatalogTombstone(it.entityId, if (it.operation == "UPSERT") "REVOKE" else it.operation) },
            fullSyncRequired = false,
        )
    }

    fun messageChanges(afterVersion: Long, afterId: Long, requestedTargetRevision: Long?, limit: Int): WechatMessageChangePage = repeatableRead { connection ->
        val safeLimit = limit.coerceIn(1, 200)
        val currentRevision = connection.catalogRevision()
        val targetRevision = requestedTargetRevision ?: currentRevision
        require(targetRevision >= afterVersion.coerceAtLeast(0)) { "目标目录版本不能早于本地版本" }
        require(targetRevision <= currentRevision) { "目标目录版本不能高于服务器当前版本" }
        if (connection.fullSyncRequired("wechat_message_catalog_changes", afterVersion)) {
            return@repeatableRead WechatMessageChangePage(targetRevision, afterVersion, afterId, false, emptyList(), emptyList(), true)
        }
        val changes = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("revision", Long::class.java),
                DSL.field("entity_id", Long::class.java),
                DSL.field("operation", String::class.java),
            )
            .from(WECHAT_MESSAGE_CATALOG_CHANGES)
            .where(
                DSL.field("revision", Long::class.java).gt(afterVersion.coerceAtLeast(0))
                    .or(
                        DSL.field("revision", Long::class.java).eq(afterVersion.coerceAtLeast(0))
                            .and(DSL.field("entity_id", Long::class.java).gt(afterId.coerceAtLeast(0))),
                    ),
            )
            .and(DSL.field("revision", Long::class.java).le(targetRevision))
            .orderBy(DSL.field("revision"), DSL.field("entity_id"))
            .limit(safeLimit + 1)
            .fetch()
            .map { CatalogChange(it.value1()!!, it.value2()!!, it.value3()!!) }
        val pageChanges = changes.take(safeLimit)
        if (connection.hasCatalogConflictAfter("wechat_message_catalog_changes", targetRevision)) {
            throw WorkOrderCatalogVersionConflictException()
        }
        val recordsById = connection.messagesByIds(pageChanges.filter { it.operation == "UPSERT" }.map(CatalogChange::entityId))
        WechatMessageChangePage(
            catalogVersion = targetRevision,
            nextVersion = pageChanges.lastOrNull()?.revision ?: afterVersion,
            nextId = pageChanges.lastOrNull()?.entityId ?: afterId,
            hasMore = changes.size > safeLimit,
            records = connection.hydrateMessages(pageChanges.mapNotNull { recordsById[it.entityId] }),
            tombstones = pageChanges.filter { it.operation != "UPSERT" || recordsById[it.entityId] == null }
                .map { CatalogTombstone(it.entityId, if (it.operation == "UPSERT") "REVOKE" else it.operation) },
            fullSyncRequired = false,
        )
    }

    fun fullWorkOrderCatalog(afterId: Long, targetRevision: Long, limit: Int): WorkOrderFullCatalogPage =
        repeatableRead { connection ->
            val currentRevision = connection.catalogRevision()
            require(targetRevision <= currentRevision) { "目标目录版本不能高于服务器当前版本" }
            if (connection.hasCatalogConflictAfter("work_order_catalog_changes", targetRevision)) {
                throw WorkOrderCatalogVersionConflictException()
            }
            val safeLimit = limit.coerceIn(1, 200)
            val records = connection.baseRecordSelect()
                .where(DSL.field("r.id", Long::class.java).gt(afterId.coerceAtLeast(0)))
                .and(DSL.field("r.status", String::class.java).ne("VOID"))
                .and(DSL.field("r.is_canonical").eq(true))
                .and(DSL.field("r.created_catalog_revision", Long::class.java).le(targetRevision))
                .and(DSL.field("r.catalog_revision", Long::class.java).le(targetRevision))
                .orderBy(DSL.field("r.id"))
                .limit(safeLimit + 1)
                .fetch()
                .map { connection.readRecord(it) }
            WorkOrderFullCatalogPage(targetRevision, records.take(safeLimit), records.size > safeLimit)
        }

    fun fullMessageCatalog(afterId: Long, targetRevision: Long, limit: Int): WechatMessageFullCatalogPage =
        repeatableRead { connection ->
            val currentRevision = connection.catalogRevision()
            require(targetRevision <= currentRevision) { "目标目录版本不能高于服务器当前版本" }
            if (connection.hasCatalogConflictAfter("wechat_message_catalog_changes", targetRevision)) {
                throw WorkOrderCatalogVersionConflictException()
            }
            val safeLimit = limit.coerceIn(1, 200)
            val records = connection.messageRecordSelect()
                .where(DSL.field("m.id", Long::class.java).gt(afterId.coerceAtLeast(0)))
                .and(connection.messageVisibleCondition())
                .and(DSL.field("m.created_catalog_revision", Long::class.java).le(targetRevision))
                .and(DSL.field("m.catalog_revision", Long::class.java).le(targetRevision))
                .orderBy(DSL.field("m.id"))
                .limit(safeLimit + 1)
                .fetch()
                .map { connection.readMessage(it, "", includeAttachments = false) }
            val page = records.take(safeLimit)
            WechatMessageFullCatalogPage(targetRevision, connection.hydrateMessages(page), records.size > safeLimit)
        }

    private fun Connection.hasCatalogConflictAfter(table: String, targetRevision: Long): Boolean {
        return JooqConfiguration.dsl(this).selectOne()
            .from(DSL.table(table))
            .where(DSL.field("revision").gt(targetRevision))
            .and(DSL.field("entity_created_revision").le(targetRevision))
            .limit(1)
            .fetchOne() != null
    }

    private fun <T> repeatableRead(block: (Connection) -> T): T = JooqConfiguration.repeatableRead(dataSource, block)

    private fun Connection.fullSyncRequired(table: String, afterVersion: Long): Boolean {
        if (afterVersion <= 0) return true
        val earliest = JooqConfiguration.dsl(this).select(DSL.min(DSL.field("revision", Long::class.java)))
            .from(DSL.table(table)).fetchOne(0, Long::class.java) ?: return true
        return afterVersion < earliest - 1
    }

    private fun Connection.recordsByIds(ids: List<Long>): Map<Long, WorkOrderRecord> {
        if (ids.isEmpty()) return emptyMap()
        return baseRecordSelect()
            .where(DSL.field("r.id", Long::class.java).`in`(ids))
            .and(DSL.field("r.is_canonical").eq(true))
            .fetch()
            .map { readRecord(it) }
            .associateBy(WorkOrderRecord::id)
    }

    private fun Connection.messagesByIds(ids: List<Long>): Map<Long, WechatMessageRecord> {
        if (ids.isEmpty()) return emptyMap()
        return messageRecordSelect()
            .where(DSL.field("m.id", Long::class.java).`in`(ids))
            .and(messageVisibleCondition())
            .fetch()
            .map { readMessage(it, "", includeAttachments = false) }
            .associateBy(WechatMessageRecord::id)
    }

    fun syncStatus(): List<WechatSourceStatus> = dataSource.connection.use { connection ->
        JooqConfiguration.dsl(connection)
            .select(
                DSL.field("source_key", String::class.java),
                DSL.field("display_name", String::class.java),
                DSL.`when`(
                    DSL.field("last_heartbeat_at").isNull()
                        .or(DSL.field("last_heartbeat_at").lt(DSL.field("CURRENT_TIMESTAMP - INTERVAL '90 seconds'"))),
                    DSL.inline("OFFLINE"),
                ).otherwise(DSL.field("collector_status", String::class.java)).`as`("collector_status"),
                DSL.field("latest_message_at", Timestamp::class.java),
                DSL.field("last_heartbeat_at", Timestamp::class.java),
                DSL.field("last_uploaded_at", Timestamp::class.java),
                DSL.field("backlog_count", Int::class.java),
                DSL.field("error_code", String::class.java),
            )
            .from(WECHAT_SOURCES)
            .orderBy(DSL.field("id"))
            .fetch()
            .map { result ->
                WechatSourceStatus(
                    sourceKey = result.get("source_key", String::class.java)!!,
                    displayName = result.get("display_name", String::class.java)!!,
                    status = result.get("collector_status", String::class.java)!!,
                    latestMessageAt = result.get("latest_message_at", Timestamp::class.java)?.toInstant(),
                    lastHeartbeatAt = result.get("last_heartbeat_at", Timestamp::class.java)?.toInstant(),
                    lastUploadedAt = result.get("last_uploaded_at", Timestamp::class.java)?.toInstant(),
                    backlogCount = result.get("backlog_count", Int::class.java) ?: 0,
                    errorCode = result.get("error_code", String::class.java),
                )
            }
    }

    fun syncIssues(): List<WechatSyncIssue> = dataSource.connection.use { connection ->
        val messageIssues = readIssues(connection.syncIssueMessageQuery())
        val imageIssues = readIssues(connection.syncIssueImageQuery())
        (messageIssues + imageIssues).sortedByDescending(WechatSyncIssue::sentAt).map { issue ->
            if (issue.imageId == null) issue else issue.copy(candidates = connection.attachmentCandidates(issue.imageId))
        }
    }

    private fun Connection.syncIssueMessageQuery(): List<org.jooq.Record> {
        val record = WORK_ORDER_RECORDS.`as`("r")
        val message = WECHAT_MESSAGES.`as`("m")
        val source = WECHAT_SOURCES.`as`("s")
        return JooqConfiguration.dsl(this).select(
                DSL.field("?::TEXT", String::class.java, "UNSEARCHABLE_MESSAGE").`as`("issue_type"),
                DSL.field("r.id", Long::class.java).`as`("record_id"),
                DSL.field("?::BIGINT", Long::class.java, null).`as`("image_id"),
                DSL.field("s.display_name", String::class.java).`as`("display_name"),
                DSL.field("m.sent_at", Timestamp::class.java).`as`("sent_at"),
                DSL.field("LEFT(m.raw_content, 240)", String::class.java).`as`("summary"),
                DSL.field("?::VARCHAR", String::class.java, null).`as`("attachment_kind"),
                DSL.field("?::TEXT", String::class.java, null).`as`("file_name"),
                DSL.field("?::INTEGER", Int::class.java, null).`as`("page_count"),
                DSL.field("?::VARCHAR", String::class.java, null).`as`("sha256"),
                DSL.field("?::VARCHAR", String::class.java, null).`as`("source_quality"),
                DSL.field("?::VARCHAR", String::class.java, null).`as`("availability"),
            )
            .from(record)
            .join(message).on(DSL.field("m.id", Long::class.java).eq(DSL.field("r.message_id", Long::class.java)))
            .join(source).on(DSL.field("s.id", Long::class.java).eq(DSL.field("m.source_id", Long::class.java)))
            .where(DSL.field("r.parse_quality", String::class.java).eq("RAW_FALLBACK"))
            .orderBy(DSL.field("m.sent_at").desc(), DSL.field("r.id").desc())
            .limit(100)
            .fetch()
    }

    private fun Connection.syncIssueImageQuery(): List<org.jooq.Record> {
        val image = WORK_ORDER_IMAGES.`as`("i")
        val source = WECHAT_SOURCES.`as`("s")
        val record = WORK_ORDER_RECORDS.`as`("r")
        val message = WECHAT_MESSAGES.`as`("m")
        val candidateCount = DSL.select(DSL.count())
            .from(record)
            .join(message).on(DSL.field("m.id", Long::class.java).eq(DSL.field("r.message_id", Long::class.java)))
            .where(DSL.field("m.source_id", Long::class.java).eq(DSL.field("i.source_id", Long::class.java)))
            .and(DSL.field("m.sender_username", String::class.java).eq(DSL.field("i.sender_username", String::class.java)))
            .and(
                DSL.field("m.sent_at", Timestamp::class.java).between(
                    DSL.field("i.sent_at - INTERVAL '2 minutes'", Timestamp::class.java),
                ).and(DSL.field("i.sent_at + INTERVAL '2 minutes'", Timestamp::class.java)),
            )
            .asField<Long>("candidate_count")
        val dsl = JooqConfiguration.dsl(this)
        val candidates = dsl.select(
                DSL.field("i.id", Long::class.java).`as`("image_id"),
                DSL.field("s.display_name", String::class.java).`as`("display_name"),
                DSL.field("i.sent_at", Timestamp::class.java).`as`("sent_at"),
                DSL.field("i.attachment_kind", String::class.java).`as`("attachment_kind"),
                DSL.field("i.file_name", String::class.java).`as`("file_name"),
                DSL.field("i.page_count", Int::class.java).`as`("page_count"),
                DSL.field("i.sha256", String::class.java).`as`("sha256"),
                DSL.field("i.source_quality", String::class.java).`as`("source_quality"),
                DSL.field("COALESCE(i.sender_display, i.sender_username, '未知发送者')", String::class.java).`as`("summary"),
                DSL.field("i.availability", String::class.java).`as`("availability"),
                candidateCount,
            )
            .from(image)
            .join(source).on(DSL.field("s.id", Long::class.java).eq(DSL.field("i.source_id", Long::class.java)))
            .where(DSL.field("i.linked_record_id", Long::class.java).isNull())
            .and(DSL.field("i.ignored_at", Timestamp::class.java).isNull())
            .and(DSL.field("i.sender_username", String::class.java).isNotNull())
            .asTable("candidates")
        return dsl.select(
                DSL.field(
                    "CASE WHEN candidate_count > 1 THEN 'ATTACHMENT_CONFLICT' ELSE 'ATTACHMENT_UNAVAILABLE' END",
                    String::class.java,
                ).`as`("issue_type"),
                DSL.field("?::BIGINT", Long::class.java, null).`as`("record_id"),
                DSL.field("image_id", Long::class.java).`as`("image_id"),
                DSL.field("display_name", String::class.java).`as`("display_name"),
                DSL.field("sent_at", Timestamp::class.java).`as`("sent_at"),
                DSL.field("summary", String::class.java).`as`("summary"),
                DSL.field("attachment_kind", String::class.java).`as`("attachment_kind"),
                DSL.field("file_name", String::class.java).`as`("file_name"),
                DSL.field("page_count", Int::class.java).`as`("page_count"),
                DSL.field("sha256", String::class.java).`as`("sha256"),
                DSL.field("source_quality", String::class.java).`as`("source_quality"),
                DSL.field("availability", String::class.java).`as`("availability"),
            )
            .from(candidates)
            .where(
                DSL.field("candidate_count", Long::class.java).gt(1L)
                    .or(DSL.field("candidate_count", Long::class.java).eq(1L).and(DSL.field("availability", String::class.java).ne("AVAILABLE"))),
            )
            .orderBy(DSL.field("sent_at").desc(), DSL.field("image_id").desc())
            .fetch()
    }

    fun syncAttachmentAssociationStats(): WechatAttachmentAssociationStats = dataSource.connection.use { connection ->
        val relatedMessage = DSL.selectOne()
            .from(WORK_ORDER_RECORDS.`as`("r"))
            .join(WECHAT_MESSAGES.`as`("m")).on(DSL.field("m.id").eq(DSL.field("r.message_id")))
            .where(DSL.field("m.source_id").eq(DSL.field("i.source_id")))
            .and(DSL.field("m.sender_username").eq(DSL.field("i.sender_username")))
            .and(
                DSL.field("m.sent_at").between(
                    DSL.field("i.sent_at - INTERVAL '2 minutes'"),
                ).and(DSL.field("i.sent_at + INTERVAL '2 minutes'")),
            )
        val relevant = JooqConfiguration.dsl(connection)
            .select(DSL.field("i.linked_record_id", Long::class.java))
            .from(WORK_ORDER_IMAGES.`as`("i"))
            .where(DSL.field("i.ignored_at").isNull)
            .and(DSL.field("i.linked_record_id").isNotNull.orExists(relatedMessage))
            .asTable("relevant_attachments")
        val row = JooqConfiguration.dsl(connection)
            .select(
                DSL.count().`as`("total_count"),
                DSL.count().filterWhere(DSL.field("linked_record_id").isNotNull).`as`("completed_count"),
                DSL.count().filterWhere(DSL.field("linked_record_id").isNull).`as`("pending_count"),
            )
            .from(relevant)
            .fetchOne() ?: error("无法读取微信附件关联统计")
        WechatAttachmentAssociationStats(
            total = row.get("total_count", Int::class.java) ?: 0,
            completed = row.get("completed_count", Int::class.java) ?: 0,
            pending = row.get("pending_count", Int::class.java) ?: 0,
        )
    }

    fun syncIntegrity(): WechatSyncIntegrity = dataSource.connection.use { connection ->
        fun count(table: String, vararg allowed: String): Int =
            JooqConfiguration.dsl(connection).selectCount()
                .from(DSL.table(table))
                .where(
                    if (allowed.size == 1) DSL.field("status", String::class.java).eq(allowed[0])
                    else DSL.field("status", String::class.java).`in`(*allowed),
                )
                .fetchOne(0, Int::class.java) ?: 0
        fun countStatusNot(table: String, excluded: String): Int =
            JooqConfiguration.dsl(connection).selectCount()
                .from(DSL.table(table))
                .where(DSL.field("status", String::class.java).ne(excluded))
                .fetchOne(0, Int::class.java) ?: 0
        fun countAvailability(table: String, vararg allowed: String): Int =
            JooqConfiguration.dsl(connection).selectCount()
                .from(DSL.table(table))
                .where(DSL.field("availability", String::class.java).`in`(*allowed))
                .fetchOne(0, Int::class.java) ?: 0
        val unconfirmed = countStatusNot("wechat_sync_batches", "ACCEPTED")
        val retry = count("wechat_attachment_upload_tasks", "RETRY_WAIT", "WAITING_UPLOAD", "UPLOADING")
        val metadata = countAvailability("work_order_images", "METADATA_ONLY", "THUMBNAIL_ONLY")
        val failed = count("wechat_attachment_upload_tasks", "FAILED")
        WechatSyncIntegrity(unconfirmed, retry, metadata, failed, when {
            failed > 0 || unconfirmed > 0 -> "有缺口"
            retry > 0 || metadata > 0 -> "上传中"
            else -> "一致"
        })
    }

    fun saveAttachmentCacheStatus(userId: Long, request: AttachmentCacheStatusRequest) = transaction { connection ->
        require(request.clientInstanceId.isNotBlank() && request.clientInstanceId.length <= 128) { "客户端实例标识无效" }
        if (request.items.isEmpty()) {
            JooqConfiguration.dsl(connection).deleteFrom(CLIENT_ATTACHMENT_CACHE_STATUS)
                .where(DSL.field("user_id").eq(userId))
                .and(DSL.field("client_instance_id").eq(request.clientInstanceId))
                .execute()
        }
        request.items.forEach { item ->
            require(item.variant in setOf("original", "preview", "thumbnail")) { "附件规格无效" }
            require(item.status in setOf("DISCOVERED", "WAITING_NETWORK", "DOWNLOADING", "PAUSED", "RETRY_WAIT", "COMPLETED", "FAILED", "REVOKED", "SOURCE_UNAVAILABLE")) { "附件缓存状态无效" }
            JooqConfiguration.dsl(connection)
                .insertInto(CLIENT_ATTACHMENT_CACHE_STATUS)
                .columns(
                    DSL.field("user_id"), DSL.field("client_instance_id"), DSL.field("manifest_revision"),
                    DSL.field("attachment_id"), DSL.field("variant"), DSL.field("status"),
                    DSL.field("downloaded_bytes"), DSL.field("expected_size"), DSL.field("sha256"),
                    DSL.field("attempt_count"), DSL.field("last_error_code"), DSL.field("updated_at"),
                )
                .values(
                    userId, request.clientInstanceId, request.manifestRevision, item.attachmentId, item.variant,
                    item.status, item.downloadedBytes.coerceAtLeast(0), item.expectedSize, item.sha256,
                    item.attemptCount.coerceAtLeast(0), item.lastErrorCode, DSL.currentTimestamp(),
                )
                .onConflict(
                    DSL.field("user_id"), DSL.field("client_instance_id"),
                    DSL.field("attachment_id"), DSL.field("variant"),
                )
                .doUpdate()
                .set(DSL.field("manifest_revision", Long::class.java), DSL.field("excluded.manifest_revision", Long::class.java))
                .set(DSL.field("status", String::class.java), DSL.field("excluded.status", String::class.java))
                .set(DSL.field("downloaded_bytes", Long::class.java), DSL.field("excluded.downloaded_bytes", Long::class.java))
                .set(DSL.field("expected_size", Long::class.java), DSL.field("excluded.expected_size", Long::class.java))
                .set(DSL.field("sha256", String::class.java), DSL.field("excluded.sha256", String::class.java))
                .set(DSL.field("attempt_count", Int::class.java), DSL.field("excluded.attempt_count", Int::class.java))
                .set(DSL.field("last_error_code", String::class.java), DSL.field("excluded.last_error_code", String::class.java))
                .set(DSL.field("updated_at"), DSL.currentTimestamp())
                .execute()
        }
        val dsl = JooqConfiguration.dsl(connection)
        val pendingStatuses = listOf("DISCOVERED", "WAITING_NETWORK", "DOWNLOADING", "PAUSED", "RETRY_WAIT")
        val aggregate = dsl
            .select(
                DSL.inline(userId).`as`("user_id"),
                DSL.inline(request.clientInstanceId).`as`("client_instance_id"),
                DSL.greatest(
                    DSL.inline(request.manifestRevision),
                    DSL.coalesce(DSL.max(DSL.field("s.manifest_revision", Long::class.java)), DSL.inline(0L)),
                ).`as`("manifest_revision"),
                DSL.count().filterWhere(DSL.field("s.status").eq("COMPLETED")).`as`("completed_count"),
                DSL.count().filterWhere(
                    DSL.field("s.status").eq("COMPLETED").and(DSL.field("i.attachment_kind").eq("PDF")),
                ).`as`("completed_pdf_count"),
                DSL.count().filterWhere(DSL.field("s.status").`in`(pendingStatuses)).`as`("pending_count"),
                DSL.count().filterWhere(DSL.field("s.status").eq("FAILED")).`as`("failed_count"),
                DSL.count().filterWhere(DSL.field("s.status").eq("SOURCE_UNAVAILABLE")).`as`("source_unavailable_count"),
                DSL.coalesce(DSL.sum(DSL.field("s.downloaded_bytes", Long::class.java)), DSL.inline(0L)).`as`("total_bytes"),
                DSL.currentTimestamp().`as`("updated_at"),
            )
            .from(CLIENT_ATTACHMENT_CACHE_STATUS.`as`("s"))
            .leftJoin(WORK_ORDER_IMAGES.`as`("i"))
            .on(DSL.field("i.id").eq(DSL.field("s.attachment_id")))
            .where(DSL.field("s.user_id").eq(userId))
            .and(DSL.field("s.client_instance_id").eq(request.clientInstanceId))
            .asTable("aggregated")
        dsl.insertInto(
            CLIENT_ATTACHMENT_CACHE_SUMMARY,
            DSL.field("user_id"),
            DSL.field("client_instance_id"),
            DSL.field("manifest_revision"),
            DSL.field("completed_count"),
            DSL.field("completed_pdf_count"),
            DSL.field("pending_count"),
            DSL.field("failed_count"),
            DSL.field("source_unavailable_count"),
            DSL.field("total_bytes"),
            DSL.field("updated_at"),
        )
            .select(
                dsl.select(
                    DSL.field("user_id"), DSL.field("client_instance_id"),
                    DSL.field("manifest_revision"), DSL.field("completed_count"),
                    DSL.field("completed_pdf_count"), DSL.field("pending_count"),
                    DSL.field("failed_count"), DSL.field("source_unavailable_count"),
                    DSL.field("total_bytes"), DSL.field("updated_at"),
                ).from(aggregate),
            )
            .onConflict(DSL.field("user_id"), DSL.field("client_instance_id"))
            .doUpdate()
            .set(DSL.field("manifest_revision", Long::class.java), DSL.field("excluded.manifest_revision", Long::class.java))
            .set(DSL.field("completed_count", Int::class.java), DSL.field("excluded.completed_count", Int::class.java))
            .set(DSL.field("completed_pdf_count", Int::class.java), DSL.field("excluded.completed_pdf_count", Int::class.java))
            .set(DSL.field("pending_count", Int::class.java), DSL.field("excluded.pending_count", Int::class.java))
            .set(DSL.field("failed_count", Int::class.java), DSL.field("excluded.failed_count", Int::class.java))
            .set(DSL.field("source_unavailable_count", Int::class.java), DSL.field("excluded.source_unavailable_count", Int::class.java))
            .set(DSL.field("total_bytes", Long::class.java), DSL.field("excluded.total_bytes", Long::class.java))
            .set(DSL.field("updated_at", Timestamp::class.java), DSL.currentTimestamp())
            .execute()
    }

    fun attachmentCacheStatusSummary(
        currentUserId: Long,
        currentClientInstanceId: String?,
        requestedPage: Int,
        pageSize: Int,
    ): AttachmentCacheStatusSummary = dataSource.connection.use { connection ->
        require(pageSize in setOf(5, 10, 20)) { "每页设备数量无效" }
        val totals = JooqConfiguration.dsl(connection)
            .select(
                DSL.count().`as`("client_count"),
                DSL.coalesce(DSL.sum(DSL.field("completed_count", Int::class.java)), DSL.inline(0)).`as`("completed_count"),
                DSL.coalesce(DSL.sum(DSL.field("completed_pdf_count", Int::class.java)), DSL.inline(0)).`as`("completed_pdf_count"),
                DSL.coalesce(DSL.sum(DSL.field("pending_count", Int::class.java)), DSL.inline(0)).`as`("pending_count"),
                DSL.coalesce(DSL.sum(DSL.field("failed_count", Int::class.java)), DSL.inline(0)).`as`("failed_count"),
                DSL.coalesce(DSL.sum(DSL.field("source_unavailable_count", Int::class.java)), DSL.inline(0)).`as`("source_unavailable_count"),
                DSL.coalesce(DSL.sum(DSL.field("total_bytes", Long::class.java)), DSL.inline(0L)).`as`("total_bytes"),
            )
            .from(CLIENT_ATTACHMENT_CACHE_SUMMARY)
            .fetchOne() ?: error("无法读取客户端缓存汇总")
        val totalsValue = CacheStatusTotals(
            totals.get("client_count", Int::class.java) ?: 0, totals.get("completed_count", Int::class.java) ?: 0,
            totals.get("completed_pdf_count", Int::class.java) ?: 0, totals.get("pending_count", Int::class.java) ?: 0,
            totals.get("failed_count", Int::class.java) ?: 0, totals.get("source_unavailable_count", Int::class.java) ?: 0,
            totals.get("total_bytes", Long::class.java) ?: 0L,
        )
        val pagination = resolveAttachmentCachePage(totalsValue.clientCount, requestedPage, pageSize)
        val totalPages = pagination.totalPages
        val page = pagination.page

        fun readClient(result: org.jooq.Record) = AttachmentCacheClientStatus(
            userId = result.get("user_id", Long::class.java)!!,
            username = result.get("username", String::class.java)!!,
            clientInstanceId = result.get("client_instance_id", String::class.java)!!,
            completedCount = result.get("completed_count", Int::class.java) ?: 0,
            completedPdfCount = result.get("completed_pdf_count", Int::class.java) ?: 0,
            pendingCount = result.get("pending_count", Int::class.java) ?: 0,
            failedCount = result.get("failed_count", Int::class.java) ?: 0,
            sourceUnavailableCount = result.get("source_unavailable_count", Int::class.java) ?: 0,
            totalBytes = result.get("total_bytes", Long::class.java) ?: 0L,
            updatedAt = result.get("updated_at", Timestamp::class.java).toInstant(),
            current = result.get("user_id", Long::class.java) == currentUserId && result.get("client_instance_id", String::class.java) == currentClientInstanceId,
        )

        val baseSelectColumns = listOf(
            DSL.field("s.user_id", Long::class.java).`as`("user_id"),
            DSL.field("u.username", String::class.java).`as`("username"),
            DSL.field("s.client_instance_id", String::class.java).`as`("client_instance_id"),
            DSL.field("s.completed_count", Int::class.java).`as`("completed_count"),
            DSL.field("s.completed_pdf_count", Int::class.java).`as`("completed_pdf_count"),
            DSL.field("s.pending_count", Int::class.java).`as`("pending_count"),
            DSL.field("s.failed_count", Int::class.java).`as`("failed_count"),
            DSL.field("s.source_unavailable_count", Int::class.java).`as`("source_unavailable_count"),
            DSL.field("s.total_bytes", Long::class.java).`as`("total_bytes"),
            DSL.field("s.updated_at", Timestamp::class.java).`as`("updated_at"),
        )
        val currentClient = currentClientInstanceId?.let { instanceId ->
            JooqConfiguration.dsl(connection).select(baseSelectColumns)
                .from(CLIENT_ATTACHMENT_CACHE_SUMMARY.`as`("s"))
                .join(USERS.`as`("u")).on(DSL.field("u.id").eq(DSL.field("s.user_id")))
                .where(DSL.field("s.user_id").eq(currentUserId).and(DSL.field("s.client_instance_id").eq(instanceId)))
                .fetchOne()
                ?.let(::readClient)
        }
        val clients = JooqConfiguration.dsl(connection).select(baseSelectColumns)
            .from(CLIENT_ATTACHMENT_CACHE_SUMMARY.`as`("s"))
            .join(USERS.`as`("u")).on(DSL.field("u.id").eq(DSL.field("s.user_id")))
            .orderBy(
                DSL.field("s.updated_at").desc(), DSL.field("s.user_id"), DSL.field("s.client_instance_id"),
            )
            .limit(pageSize).offset((page - 1) * pageSize)
            .fetch().map(::readClient)
        AttachmentCacheStatusSummary(
            clientCount = totalsValue.clientCount,
            completedCount = totalsValue.completedCount,
            completedPdfCount = totalsValue.completedPdfCount,
            pendingCount = totalsValue.pendingCount,
            failedCount = totalsValue.failedCount,
            sourceUnavailableCount = totalsValue.sourceUnavailableCount,
            totalBytes = totalsValue.totalBytes,
            currentClient = currentClient,
            clients = clients,
            page = page,
            pageSize = pageSize,
            totalItems = totalsValue.clientCount,
            totalPages = totalPages,
        )
    }

    fun correctRecord(recordId: Long, correction: WorkOrderCorrection): WorkOrderRecord = transaction { connection ->
        require(correction.orderNumber?.isNotBlank() == true || correction.rawPlate?.isNotBlank() == true) {
            "单号和车牌至少填写一项"
        }
        require(correction.status in setOf("ACTIVE", "VOID")) { "车单状态无效" }
        val existingRow = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("m.raw_content", String::class.java).`as`("raw_content"),
                DSL.field("m.source_id", Long::class.java).`as`("source_id"),
                DSL.field("m.id", Long::class.java).`as`("message_id"),
                DSL.field("r.order_year", Int::class.java).`as`("order_year"),
                DSL.field("r.order_number", String::class.java).`as`("order_number"),
                DSL.field(
                    "EXTRACT(YEAR FROM m.sent_at AT TIME ZONE 'Asia/Shanghai')::INTEGER",
                    Int::class.java,
                ).`as`("sent_year"),
            )
            .from(WORK_ORDER_RECORDS.`as`("r"))
            .join(WECHAT_MESSAGES.`as`("m")).on(DSL.field("m.id").eq(DSL.field("r.message_id")))
            .where(DSL.field("r.id", Long::class.java).eq(recordId))
            .forUpdate()
            .fetchOne() ?: throw WorkOrderNotFoundException()
        val existing = CorrectedRecordGroup(
            rawContent = existingRow.get("raw_content", String::class.java)!!,
            sourceId = existingRow.get("source_id", Long::class.java)!!,
            messageId = existingRow.get("message_id", Long::class.java)!!,
            orderYear = existingRow.get("order_year", Int::class.java),
            orderNumber = existingRow.get("order_number", String::class.java),
            sentYear = existingRow.get("sent_year", Int::class.java)!!,
        )
        val revision = connection.nextCatalogRevision()
        val searchable = WorkOrderParser.normalizeSearchText(
            listOfNotNull(existing.rawContent, correction.orderNumber, correction.rawPlate, correction.vehicleType, correction.location, correction.reason, correction.remarks)
                .joinToString(" "),
        )
        val correctedOrderNumber = correction.orderNumber?.trim()
        val correctedOrderYear = correctedOrderNumber?.let { existing.sentYear }
        val changed = JooqConfiguration.dsl(connection)
            .update(WORK_ORDER_RECORDS)
            .set(DSL.field("order_number", String::class.java), correctedOrderNumber)
            .set(DSL.field("raw_plate", String::class.java), correction.rawPlate?.trim())
            .set(DSL.field("normalized_plate", String::class.java), correction.rawPlate?.let(WorkOrderParser::normalizeSearchText))
            .set(DSL.field("vehicle_type", String::class.java), correction.vehicleType?.trim())
            .set(DSL.field("declared_people", Int::class.java), correction.declaredPeople)
            .set(DSL.field("raw_valid_time", String::class.java), correction.rawValidTime?.trim())
            .set(DSL.field("location", String::class.java), correction.location?.trim())
            .set(DSL.field("verification_method", String::class.java), correction.verificationMethod?.trim())
            .set(DSL.field("reason", String::class.java), correction.reason?.trim())
            .set(DSL.field("remarks", String::class.java), correction.remarks?.trim())
            .set(DSL.field("status", String::class.java), correction.status)
            .set(DSL.field("parse_quality", String::class.java), "PARTIAL")
            .set(DSL.field("searchable_text", String::class.java), searchable)
            .set(DSL.field("order_year", Int::class.java), correctedOrderYear)
            .set(DSL.field("is_canonical", Boolean::class.java), false)
            .set(DSL.field("catalog_revision", Long::class.java), revision)
            .set(DSL.field("parsed_at", Timestamp::class.java), DSL.currentTimestamp())
            .where(DSL.field("id", Long::class.java).eq(recordId))
            .execute()
        if (changed == 0) throw WorkOrderNotFoundException()
        JooqConfiguration.dsl(connection)
            .update(WECHAT_MESSAGES)
            .set(DSL.field("referenced_order_number", String::class.java), correctedOrderNumber)
            .set(DSL.field("referenced_order_year", Int::class.java), correctedOrderYear)
            .set(DSL.field("catalog_revision", Long::class.java), revision)
            .where(DSL.field("id", Long::class.java).eq(existing.messageId))
            .execute()
        if (existing.orderYear != null && existing.orderNumber != null) {
            connection.recomputeCanonicalGroup(existing.sourceId, existing.orderYear, existing.orderNumber, revision)
        }
        if (correctedOrderYear != null &&
            (correctedOrderYear != existing.orderYear || correctedOrderNumber != existing.orderNumber)
        ) {
            connection.recomputeCanonicalGroup(existing.sourceId, correctedOrderYear, checkNotNull(correctedOrderNumber), revision)
        }
        val detailRow = connection.baseRecordSelect()
            .where(DSL.field("r.id", Long::class.java).eq(recordId))
            .fetchOne() ?: throw WorkOrderNotFoundException()
        connection.readRecord(detailRow)
    }

    fun upsertImage(upload: WorkOrderImageUpload): Long = transaction { connection ->
        requireKnownSource(upload.sourceKey, upload.sourceName)
        val sourceId = connection.upsertSourceReturning(upload.sourceKey, upload.sourceName)
        val existing = JooqConfiguration.dsl(connection).select(
            DSL.field("id", Long::class.java), DSL.field("source_quality", String::class.java),
        ).from(WORK_ORDER_IMAGES)
            .where(DSL.field("source_id").eq(sourceId))
            .and(DSL.field("local_attachment_id").eq(upload.localAttachmentId))
            .fetchOne()?.let { it.get(0, Long::class.java)!! to it.get(1, String::class.java) }
        val imageId = if (existing == null) {
            JooqConfiguration.dsl(connection).insertInto(WORK_ORDER_IMAGES)
                .set(DSL.field("source_id", Long::class.java), sourceId)
                .set(DSL.field("local_attachment_id", String::class.java), upload.localAttachmentId)
                .set(DSL.field("sender_username", String::class.java), upload.senderUsername)
                .set(DSL.field("sender_display", String::class.java), upload.senderDisplay)
                .set(DSL.field("sent_at", Timestamp::class.java), Timestamp.from(upload.sentAt))
                .set(DSL.field("sha256", String::class.java), upload.sha256)
                .set(DSL.field("original_content_type", String::class.java), upload.originalContentType)
                .set(DSL.field("original_size", Long::class.java), upload.originalSize)
                .set(DSL.field("original_path", String::class.java), upload.originalPath)
                .set(DSL.field("preview_path", String::class.java), upload.previewPath)
                .set(DSL.field("preview_size", Long::class.java), upload.previewSize)
                .set(DSL.field("thumbnail_path", String::class.java), upload.thumbnailPath)
                .set(DSL.field("thumbnail_size", Long::class.java), upload.thumbnailSize)
                .set(DSL.field("availability", String::class.java), upload.availability)
                .set(DSL.field("attachment_kind", String::class.java), upload.attachmentKind)
                .set(DSL.field("file_name", String::class.java), upload.fileName)
                .set(DSL.field("page_count", Int::class.java), upload.pageCount)
                .set(DSL.field("source_quality", String::class.java), upload.sourceQuality)
                .returning(DSL.field("id"))
                .fetchOne(0, Long::class.java)!!
        } else {
            val (existingId, existingQuality) = existing
            val hasPayload = listOf(upload.originalPath, upload.previewPath, upload.thumbnailPath).any { it != null }
            if (hasPayload && shouldReplaceAttachmentQuality(existingQuality, upload.sourceQuality)) {
                JooqConfiguration.dsl(connection)
                    .update(WORK_ORDER_IMAGES)
                    .set(DSL.field("sender_username", String::class.java), upload.senderUsername)
                    .set(DSL.field("sender_display", String::class.java), upload.senderDisplay)
                    .set(DSL.field("sent_at", Timestamp::class.java), Timestamp.from(upload.sentAt))
                    .set(DSL.field("sha256", String::class.java), upload.sha256)
                    .set(DSL.field("original_content_type", String::class.java), upload.originalContentType)
                    .set(DSL.field("original_size", Long::class.java), upload.originalSize)
                    .set(DSL.field("original_path", String::class.java), upload.originalPath)
                    .set(DSL.field("preview_path", String::class.java), upload.previewPath)
                    .set(DSL.field("preview_size", Long::class.java), upload.previewSize)
                    .set(DSL.field("thumbnail_path", String::class.java), upload.thumbnailPath)
                    .set(DSL.field("thumbnail_size", Long::class.java), upload.thumbnailSize)
                    .set(DSL.field("availability", String::class.java), upload.availability)
                    .set(DSL.field("attachment_kind", String::class.java), upload.attachmentKind)
                    .set(DSL.field("file_name", String::class.java), upload.fileName)
                    .set(DSL.field("page_count", Int::class.java), upload.pageCount)
                    .set(DSL.field("source_quality", String::class.java), upload.sourceQuality)
                    .where(DSL.field("id", Long::class.java).eq(existingId))
                    .execute()
            } else {
                JooqConfiguration.dsl(connection)
                    .update(WORK_ORDER_IMAGES)
                    .set(DSL.field("sender_username", String::class.java), upload.senderUsername)
                    .set(DSL.field("sender_display", String::class.java), upload.senderDisplay)
                    .set(DSL.field("sent_at", Timestamp::class.java), Timestamp.from(upload.sentAt))
                    .set(DSL.field("attachment_kind", String::class.java), upload.attachmentKind)
                    .set(
                        DSL.field("file_name", String::class.java),
                        DSL.coalesce(DSL.inline(upload.fileName), DSL.field("file_name", String::class.java)),
                    )
                    .set(
                        DSL.field("page_count", Int::class.java),
                        DSL.coalesce(DSL.inline(upload.pageCount), DSL.field("page_count", Int::class.java)),
                    )
                    .where(DSL.field("id", Long::class.java).eq(existingId))
                    .execute()
            }
            existingId
        }
        JooqConfiguration.dsl(connection)
            .insertInto(WECHAT_ATTACHMENT_UPLOAD_TASKS)
            .columns(
                DSL.field("source_id"), DSL.field("local_attachment_id"), DSL.field("local_message_id"),
                DSL.field("attachment_kind"), DSL.field("file_name"), DSL.field("source_quality"),
                DSL.field("original_size"), DSL.field("sha256"), DSL.field("status"), DSL.field("updated_at"),
            )
            .values(
                sourceId, upload.localAttachmentId, upload.localMessageId, upload.attachmentKind, upload.fileName,
                upload.sourceQuality, upload.originalSize, upload.sha256,
                if (upload.originalPath != null) "UPLOADED" else "METADATA_ONLY", DSL.currentTimestamp(),
            )
            .onConflict(DSL.field("source_id"), DSL.field("local_attachment_id"))
            .doUpdate()
            .set(
                DSL.field("local_message_id", Long::class.java),
                DSL.coalesce(
                    DSL.field("excluded.local_message_id", Long::class.java),
                    DSL.field("wechat_attachment_upload_tasks.local_message_id", Long::class.java),
                ),
            )
            .set(
                DSL.field("file_name", String::class.java),
                DSL.coalesce(
                    DSL.field("excluded.file_name", String::class.java),
                    DSL.field("wechat_attachment_upload_tasks.file_name", String::class.java),
                ),
            )
            .set(DSL.field("source_quality", String::class.java), DSL.field("excluded.source_quality", String::class.java))
            .set(
                DSL.field("original_size", Long::class.java),
                DSL.coalesce(
                    DSL.field("excluded.original_size", Long::class.java),
                    DSL.field("wechat_attachment_upload_tasks.original_size", Long::class.java),
                ),
            )
            .set(
                DSL.field("sha256", String::class.java),
                DSL.coalesce(
                    DSL.field("excluded.sha256", String::class.java),
                    DSL.field("wechat_attachment_upload_tasks.sha256", String::class.java),
                ),
            )
            .set(
                DSL.field("status", String::class.java),
                DSL.`when`(
                    DSL.field("excluded.source_quality", String::class.java).`in`("ORIGINAL", "HIGH_DEFINITION"),
                    DSL.inline("UPLOADED"),
                ).otherwise(DSL.field("wechat_attachment_upload_tasks.status", String::class.java)),
            )
            .set(DSL.field("updated_at"), DSL.currentTimestamp())
            .execute()
        connection.autoAssociateImage(imageId, sourceId, upload.localMessageId, upload.senderUsername, upload.sentAt)
        connection.autoAssociateMessageAttachment(imageId, sourceId, upload.senderUsername, upload.sentAt)
        connection.alignAttachmentWithCanonical(imageId)
        connection.touchAttachmentOwners(imageId)
        imageId
    }

    fun messageAttachmentVariant(messageId: Long, attachmentId: Long, variant: String): StoredImageVariant = dataSource.connection.use { connection ->
        val spec = variantColumns(variant)
        selectVariant(connection, spec) { dsl ->
            dsl.variantSelect(spec)
                .where(DSL.field("id").eq(attachmentId))
                .and(DSL.field("linked_message_id").eq(messageId))
                .and(DSL.field("availability").eq("AVAILABLE"))
        }
    }

    fun attachmentCatalog(
        afterId: Long,
        limit: Int,
        workOrderAllowed: Boolean = true,
        messageAllowed: Boolean = true,
    ): WorkOrderAttachmentCatalogPage = dataSource.connection.use { connection ->
        val rows = JooqConfiguration.dsl(connection)
            .select(
                DSL.field("id", Long::class.java).`as`("id"),
                DSL.field("attachment_kind", String::class.java).`as`("attachment_kind"),
                DSL.field("file_name", String::class.java).`as`("file_name"),
                DSL.field("sha256", String::class.java).`as`("sha256"),
                DSL.field("original_content_type", String::class.java).`as`("original_content_type"),
                DSL.field("original_size", Long::class.java).`as`("original_size"),
                DSL.field("sent_at", Timestamp::class.java).`as`("sent_at"),
                DSL.field("original_path IS NOT NULL", Boolean::class.java).`as`("original_available"),
                DSL.field("preview_path IS NOT NULL", Boolean::class.java).`as`("preview_available"),
                DSL.field("thumbnail_path IS NOT NULL", Boolean::class.java).`as`("thumbnail_available"),
                DSL.field("availability", String::class.java).`as`("availability"),
                DSL.field("source_quality", String::class.java).`as`("source_quality"),
                DSL.field("page_count", Int::class.java).`as`("page_count"),
            )
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("id", Long::class.java).gt(afterId.coerceAtLeast(0L)))
            .and(DSL.field("ignored_at").isNull)
            .and(
                DSL.field("original_path").isNotNull
                    .or(DSL.field("preview_path").isNotNull)
                    .or(DSL.field("thumbnail_path").isNotNull),
            )
            .and(
                DSL.field("linked_record_id").isNotNull.and(DSL.inline(workOrderAllowed))
                    .or(DSL.field("linked_record_id").isNull.and(DSL.inline(messageAllowed))),
            )
            .orderBy(DSL.field("id"))
            .limit(limit + 1)
            .fetch()
            .map { result ->
            WorkOrderAttachmentCatalogItem(
                id = result.get("id", Long::class.java)!!,
                kind = result.get("attachment_kind", String::class.java)!!,
                fileName = result.get("file_name", String::class.java),
                sha256 = result.get("sha256", String::class.java),
                contentType = result.get("original_content_type", String::class.java),
                originalSize = result.get("original_size", Long::class.java),
                sentAt = result.get("sent_at", Timestamp::class.java)?.toInstant(),
                originalAvailable = result.get("original_available", Boolean::class.java) ?: false,
                previewAvailable = result.get("preview_available", Boolean::class.java) ?: false,
                thumbnailAvailable = result.get("thumbnail_available", Boolean::class.java) ?: false,
                availability = result.get("availability", String::class.java)!!,
                sourceQuality = result.get("source_quality", String::class.java),
                pageCount = result.get("page_count", Int::class.java),
            )
        }
        WorkOrderAttachmentCatalogPage(rows.take(limit), rows.size > limit)
    }

    fun attachmentBelongsToWorkOrder(attachmentId: Long): Boolean = dataSource.connection.use { connection ->
        val row = JooqConfiguration.dsl(connection)
            .select(DSL.field("linked_record_id", Long::class.java))
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("id", Long::class.java).eq(attachmentId).and(DSL.field("ignored_at").isNull))
            .fetchOne() ?: throw WorkOrderNotFoundException()
        row.value1() != null
    }

    fun attachmentVariant(attachmentId: Long, variant: String): StoredImageVariant = dataSource.connection.use { connection ->
        val spec = variantColumns(variant)
        selectVariant(connection, spec) { dsl ->
            dsl.variantSelect(spec)
                .where(DSL.field("id").eq(attachmentId).and(DSL.field("ignored_at").isNull()))
        }
    }

    fun imageVariant(recordId: Long, imageId: Long, variant: String): StoredImageVariant = dataSource.connection.use { connection ->
        val spec = variantColumns(variant)
        selectVariant(connection, spec) { dsl ->
            dsl.variantSelect(spec)
                .where(DSL.field("id").eq(imageId))
                .and(DSL.field("linked_record_id").eq(recordId))
                .and(availabilityCondition(variant))
        }
    }

    fun adminImageVariant(imageId: Long, variant: String): StoredImageVariant = dataSource.connection.use { connection ->
        val spec = variantColumns(variant)
        selectVariant(connection, spec) { dsl ->
            dsl.variantSelect(spec).where(DSL.field("id").eq(imageId)).and(availabilityCondition(variant))
        }
    }

    private fun availabilityCondition(variant: String): org.jooq.Condition =
        if (variant == "thumbnail") {
            DSL.field("availability").`in`("AVAILABLE", "THUMBNAIL_ONLY")
        } else {
            DSL.field("availability").eq("AVAILABLE")
        }

    private fun selectVariant(
        connection: Connection,
        spec: VariantColumnSpec,
        filter: (org.jooq.DSLContext) -> org.jooq.SelectConditionStep<*>,
    ): StoredImageVariant {
        val row = filter(JooqConfiguration.dsl(connection)).fetchOne() ?: throw WorkOrderNotFoundException()
        return StoredImageVariant(
            row.get(0, String::class.java) ?: throw WorkOrderNotFoundException(),
            row.get(1, String::class.java) ?: "application/octet-stream",
            row.get(2, Long::class.java)!!,
            row.get(3, String::class.java)!!,
        )
    }

    private fun org.jooq.DSLContext.variantSelect(spec: VariantColumnSpec): org.jooq.SelectJoinStep<org.jooq.Record4<String, String?, Long, String>> =
        select(
            DSL.field(spec.pathField, String::class.java),
            spec.contentTypeField,
            DSL.field(spec.sizeField, Long::class.java),
            DSL.field("sha256", String::class.java),
        ).from(WORK_ORDER_IMAGES)

    fun associateImage(imageId: Long, recordId: Long?) = transaction { connection ->
        val previous = JooqConfiguration.dsl(connection).select(DSL.field("linked_record_id", Long::class.java))
            .from(WORK_ORDER_IMAGES).where(DSL.field("id").eq(imageId)).forUpdate().fetchOne()
            ?: throw WorkOrderNotFoundException()
        val previousRecordId = previous.get(0, Long::class.java)
        if (recordId != null) {
            val recordExists = JooqConfiguration.dsl(connection).selectOne()
                .from(WORK_ORDER_RECORDS)
                .where(DSL.field("id", Long::class.java).eq(recordId))
                .fetchOne() != null
            if (!recordExists) throw WorkOrderNotFoundException()
        }
        val changed = JooqConfiguration.dsl(connection).update(WORK_ORDER_IMAGES)
            .set(DSL.field("linked_record_id", Long::class.java), recordId)
            .set(DSL.field("association_method", String::class.java), recordId?.let { "MANUAL" })
            .where(DSL.field("id").eq(imageId))
            .execute()
        if (changed == 0) throw WorkOrderNotFoundException()
        connection.touchAttachmentOwners(imageId, listOfNotNull(previousRecordId))
    }

    fun ignoreImage(imageId: Long) = transaction { connection ->
        val changed = JooqConfiguration.dsl(connection).update(WORK_ORDER_IMAGES)
            .set(DSL.field("ignored_at", Timestamp::class.java), DSL.field("CURRENT_TIMESTAMP", Timestamp::class.java))
            .where(DSL.field("id").eq(imageId))
            .execute()
        if (changed == 0) throw WorkOrderNotFoundException()
        connection.touchAttachmentOwners(imageId)
    }

    private fun Connection.autoAssociateImage(imageId: Long, sourceId: Long, localMessageId: String?, senderUsername: String?, sentAt: Instant) {
        if (!localMessageId.isNullOrBlank()) {
            val messageId = JooqConfiguration.dsl(this)
                .select(DSL.field("id", Long::class.java))
                .from(WECHAT_MESSAGES)
                .where(DSL.field("source_id").eq(sourceId).and(DSL.field("local_message_id").eq(localMessageId)))
                .fetchOne(0, Long::class.java)
            if (messageId != null) {
                val updated = JooqConfiguration.dsl(this)
                    .update(WORK_ORDER_IMAGES)
                    .set(DSL.field("linked_message_id"), messageId)
                    .where(DSL.field("id").eq(imageId).and(DSL.field("linked_message_id").isNull))
                    .execute()
                if (updated > 0) return
            }
        }
        if (senderUsername.isNullOrBlank()) return
        val orderSeconds = DSL.field("EXTRACT(EPOCH FROM (m.sent_at - ?))", java.math.BigDecimal::class.java, Timestamp.from(sentAt))
        val newerConflict = DSL.selectOne()
            .from(WORK_ORDER_RECORDS.`as`("newer_record"))
            .join(WECHAT_MESSAGES.`as`("newer_message"))
            .on(DSL.field("newer_message.id").eq(DSL.field("newer_record.message_id")))
            .where(DSL.field("newer_message.source_id").eq(DSL.field("m.source_id")))
            .and(DSL.field("newer_message.sender_username").eq(DSL.field("m.sender_username")))
            .and(DSL.field("newer_message.sent_at").gt(DSL.field("m.sent_at")))
            .and(DSL.field("newer_message.sent_at").le(Timestamp.from(sentAt)))
        val candidates = JooqConfiguration.dsl(this)
            .select(DSL.field("r.id", Long::class.java))
            .from(WORK_ORDER_RECORDS.`as`("r"))
            .join(WECHAT_MESSAGES.`as`("m"))
            .on(DSL.field("m.id").eq(DSL.field("r.message_id")))
            .where(DSL.field("m.source_id").eq(sourceId))
            .and(DSL.field("m.sender_username").eq(senderUsername))
            .and(DSL.field("m.sent_at").between(Timestamp.from(sentAt.minusSeconds(120))).and(Timestamp.from(sentAt.plusSeconds(120))))
            .andNotExists(newerConflict)
            .orderBy(
                DSL.abs(orderSeconds),
                DSL.field("m.sent_at").desc(),
                DSL.field("r.id").desc(),
            )
            .limit(2)
            .fetch(0, Long::class.java)
        if (candidates.size == 1) {
            JooqConfiguration.dsl(this)
                .update(WORK_ORDER_IMAGES)
                .set(DSL.field("linked_record_id"), candidates.single())
                .set(DSL.field("association_method"), "AUTO")
                .where(DSL.field("id").eq(imageId).and(DSL.field("association_method").isNull))
                .execute()
        }
    }

    private fun Connection.autoAssociateMessageAttachment(attachmentId: Long, sourceId: Long, senderUsername: String?, sentAt: Instant) {
        if (senderUsername.isNullOrBlank()) return
        val orderSeconds = DSL.field("EXTRACT(EPOCH FROM (m.sent_at - ?))", java.math.BigDecimal::class.java, Timestamp.from(sentAt))
        val candidates = JooqConfiguration.dsl(this)
            .select(DSL.field("m.id", Long::class.java))
            .from(WECHAT_MESSAGES.`as`("m"))
            .where(DSL.field("m.source_id").eq(sourceId))
            .and(DSL.field("m.sender_username").eq(senderUsername))
            .and(DSL.field("m.business_type").eq("ATTACHMENT_WORK_ORDER"))
            .and(DSL.field("m.sent_at").between(Timestamp.from(sentAt.minusSeconds(120))).and(Timestamp.from(sentAt.plusSeconds(120))))
            .orderBy(DSL.abs(orderSeconds), DSL.field("m.id").desc())
            .limit(2)
            .fetch(0, Long::class.java)
        if (candidates.size == 1) {
            JooqConfiguration.dsl(this)
                .update(WORK_ORDER_IMAGES)
                .set(DSL.field("linked_message_id"), candidates.single())
                .where(DSL.field("id").eq(attachmentId).and(DSL.field("linked_message_id").isNull))
                .execute()
        }
    }

    private fun Connection.autoAssociatePendingImages(
        messageId: Long,
        recordId: Long?,
        sourceId: Long,
        senderUsername: String?,
        sentAt: Instant,
    ) {
        if (senderUsername.isNullOrBlank()) return
        val orderSeconds = DSL.field("EXTRACT(EPOCH FROM (sent_at - ?))", java.math.BigDecimal::class.java, Timestamp.from(sentAt))
        val imageIds = JooqConfiguration.dsl(this)
            .select(DSL.field("id", Long::class.java))
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("source_id").eq(sourceId))
            .and(DSL.field("sender_username").eq(senderUsername))
            .and(DSL.field("sent_at").between(Timestamp.from(sentAt.minusSeconds(120))).and(Timestamp.from(sentAt.plusSeconds(120))))
            .and(DSL.field("linked_record_id").isNull)
            .and(DSL.field("linked_message_id").isNull)
            .orderBy(DSL.abs(orderSeconds), DSL.field("id").desc())
            .limit(2)
            .fetch(0, Long::class.java)
        if (imageIds.size != 1) return
        JooqConfiguration.dsl(this)
            .update(WORK_ORDER_IMAGES)
            .set(DSL.field("linked_record_id", Long::class.java), recordId)
            .set(DSL.field("linked_message_id", Long::class.java), messageId)
            .set(DSL.field("association_method"), "AUTO")
            .where(
                DSL.field("id").eq(imageIds.single())
                    .and(DSL.field("linked_record_id").isNull)
                    .and(DSL.field("linked_message_id").isNull),
            )
            .execute()
    }

    private fun Connection.alignAttachmentWithCanonical(attachmentId: Long) {
        val groupRow = JooqConfiguration.dsl(this)
            .select(
                DSL.field("current_message.source_id", Long::class.java),
                DSL.field("current_record.order_year", Int::class.java),
                DSL.field("current_record.order_number", String::class.java),
            )
            .from(WORK_ORDER_IMAGES.`as`("image"))
            .join(WORK_ORDER_RECORDS.`as`("current_record"))
            .on(DSL.field("current_record.id").eq(DSL.field("image.linked_record_id")))
            .join(WECHAT_MESSAGES.`as`("current_message"))
            .on(DSL.field("current_message.id").eq(DSL.field("current_record.message_id")))
            .where(DSL.field("image.id").eq(attachmentId))
            .and(DSL.field("current_record.order_number").isNotNull)
            .and(DSL.field("current_record.order_year").isNotNull)
            .fetchOne() ?: return
        val sourceId = groupRow.value1()!!
        val orderYear = groupRow.value2()!!
        val orderNumber = groupRow.value3()!!
        val canonicalRecordId = JooqConfiguration.dsl(this)
            .select(DSL.field("r.id", Long::class.java))
            .from(WORK_ORDER_RECORDS.`as`("r"))
            .join(WECHAT_MESSAGES.`as`("m"))
            .on(DSL.field("m.id").eq(DSL.field("r.message_id")))
            .where(DSL.field("m.source_id").eq(sourceId))
            .and(DSL.field("r.order_year").eq(orderYear))
            .and(DSL.field("r.order_number").eq(orderNumber))
            .and(DSL.field("r.is_canonical").eq(true))
            .limit(1)
            .fetchOne(0, Long::class.java) ?: return
        JooqConfiguration.dsl(this)
            .update(WORK_ORDER_IMAGES)
            .set(DSL.field("linked_record_id"), canonicalRecordId)
            .where(DSL.field("id").eq(attachmentId))
            .execute()
        val supportingMessageIds = JooqConfiguration.dsl(this)
            .select(DSL.field("message.id", Long::class.java))
            .from(WORK_ORDER_IMAGES.`as`("image"))
            .join(WECHAT_MESSAGES.`as`("message"))
            .on(DSL.field("message.source_id").eq(sourceId))
            .join(WORK_ORDER_RECORDS.`as`("record"))
            .on(DSL.field("record.message_id").eq(DSL.field("message.id")))
            .where(DSL.field("image.id").eq(attachmentId))
            .and(DSL.field("record.order_year").eq(orderYear))
            .and(DSL.field("record.order_number").eq(orderNumber))
            .and(DSL.field("record.is_canonical").eq(false))
            .and(DSL.field("message.business_type").eq("ATTACHMENT_WORK_ORDER"))
            .orderBy(
                DSL.field("message.sender_username").isDistinctFrom(DSL.field("image.sender_username")),
                DSL.abs(DSL.field("EXTRACT(EPOCH FROM (message.sent_at - image.sent_at))", java.math.BigDecimal::class.java)),
                DSL.field("message.id").desc(),
            )
            .limit(2)
            .fetch(0, Long::class.java)
        if (supportingMessageIds.size == 1) {
            JooqConfiguration.dsl(this)
                .update(WORK_ORDER_IMAGES)
                .set(DSL.field("linked_message_id"), supportingMessageIds.single())
                .where(DSL.field("id").eq(attachmentId).and(DSL.field("linked_message_id").isDistinctFrom(supportingMessageIds.single())))
                .execute()
        }
    }

    private fun Connection.touchAttachmentOwners(imageId: Long, additionalRecordIds: List<Long> = emptyList()) {
        val ownerRow = JooqConfiguration.dsl(this)
            .select(DSL.field("linked_record_id", Long::class.java), DSL.field("linked_message_id", Long::class.java))
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("id", Long::class.java).eq(imageId))
            .fetchOne() ?: throw WorkOrderNotFoundException()
        val owners = AttachmentOwners(
            recordIds = (additionalRecordIds + listOfNotNull(ownerRow.value1())).distinct(),
            messageIds = listOfNotNull(ownerRow.value2()),
        )
        if (owners.recordIds.isEmpty() && owners.messageIds.isEmpty()) return
        val revision = nextCatalogRevision()
        if (owners.recordIds.isNotEmpty()) {
            JooqConfiguration.dsl(this)
                .update(WORK_ORDER_RECORDS)
                .set(DSL.field("catalog_revision"), revision)
                .where(DSL.field("id", Long::class.java).`in`(owners.recordIds))
                .execute()
        }
        if (owners.messageIds.isNotEmpty()) {
            JooqConfiguration.dsl(this)
                .update(WECHAT_MESSAGES)
                .set(DSL.field("catalog_revision"), revision)
                .where(DSL.field("id", Long::class.java).`in`(owners.messageIds))
                .execute()
        }
    }

    private fun Connection.insertWorkOrder(messageId: Long, parsed: ParsedWorkOrder, orderYear: Int?, revision: Long): Long {
        val recordId = JooqConfiguration.dsl(this).insertInto(WORK_ORDER_RECORDS)
            .set(DSL.field("message_id", Long::class.java), messageId)
            .set(DSL.field("order_number", String::class.java), parsed.orderNumber)
            .set(DSL.field("raw_plate", String::class.java), parsed.rawPlate)
            .set(DSL.field("normalized_plate", String::class.java), parsed.normalizedPlate)
            .set(DSL.field("vehicle_type", String::class.java), parsed.vehicleType)
            .set(DSL.field("declared_people", Int::class.java), parsed.declaredPeople)
            .set(DSL.field("raw_valid_time", String::class.java), parsed.rawValidTime)
            .set(DSL.field("location", String::class.java), parsed.location)
            .set(DSL.field("verification_method", String::class.java), parsed.verificationMethod)
            .set(DSL.field("reason", String::class.java), parsed.reason)
            .set(DSL.field("remarks", String::class.java), parsed.remarks)
            .set(DSL.field("status", String::class.java), parsed.status)
            .set(DSL.field("parse_quality", String::class.java), parsed.parseQuality)
            .set(DSL.field("searchable_text", String::class.java), parsed.searchableText)
            .set(DSL.field("order_year", Int::class.java), orderYear)
            .set(DSL.field("is_canonical", Boolean::class.java), false)
            .set(DSL.field("catalog_revision", Long::class.java), revision)
            .returning(DSL.field("id"))
            .fetchOne(0, Long::class.java)!!
        parsed.people.forEachIndexed { index, person ->
            JooqConfiguration.dsl(this)
                .insertInto(WORK_ORDER_PEOPLE)
                .columns(
                    DSL.field("record_id"), DSL.field("sequence_number"),
                    DSL.field("raw_line"), DSL.field("person_name"), DSL.field("identity_number"),
                )
                .values(recordId, index, person.rawLine, person.name, person.identityNumber)
                .execute()
        }
        parsed.vehicles.forEachIndexed { index, vehicle ->
            JooqConfiguration.dsl(this)
                .insertInto(WORK_ORDER_VEHICLES)
                .columns(
                    DSL.field("record_id"), DSL.field("sequence_number"),
                    DSL.field("raw_description"), DSL.field("raw_plate"),
                    DSL.field("normalized_plate"), DSL.field("vehicle_type"),
                )
                .values(recordId, index, vehicle.rawDescription, vehicle.rawPlate, vehicle.normalizedPlate, vehicle.vehicleType)
                .execute()
        }
        return recordId
    }

    private fun Connection.recomputeCanonicalGroup(sourceId: Long, orderYear: Int, orderNumber: String, revision: Long) {
        JooqConfiguration.dsl(this).select(
            DSL.field("pg_advisory_xact_lock({0}, {1})", sourceId.hashCode(), 31 * orderYear + orderNumber.hashCode()),
        ).fetch()
        val records = JooqConfiguration.dsl(this)
            .select(
                DSL.field("r.id", Long::class.java),
                DSL.field("r.message_id", Long::class.java),
                DSL.field("m.business_type", String::class.java),
            )
            .from(WORK_ORDER_RECORDS.`as`("r"))
            .join(WECHAT_MESSAGES.`as`("m"))
            .on(DSL.field("m.id").eq(DSL.field("r.message_id")))
            .where(DSL.field("m.source_id").eq(sourceId))
            .and(DSL.field("r.order_year").eq(orderYear))
            .and(DSL.field("r.order_number").eq(orderNumber))
            .orderBy(
                DSL.`when`(DSL.field("r.status").eq("VOID"), DSL.inline(0)).otherwise(DSL.inline(1)),
                DSL.`when`(DSL.field("m.business_type").eq("STRUCTURED_WORK_ORDER"), DSL.inline(0)).otherwise(DSL.inline(1)),
                DSL.`when`(DSL.field("r.parse_quality").eq("COMPLETE"), DSL.inline(0))
                    .`when`(DSL.field("r.parse_quality").eq("PARTIAL"), DSL.inline(1)).otherwise(DSL.inline(2)),
                DSL.field("(r.raw_plate IS NOT NULL)::INTEGER + (r.raw_valid_time IS NOT NULL)::INTEGER + " +
                    "(r.location IS NOT NULL)::INTEGER + (r.reason IS NOT NULL)::INTEGER + " +
                    "(r.remarks IS NOT NULL)::INTEGER").desc(),
                DSL.field("m.sent_at").desc(),
                DSL.field("r.id").desc(),
            )
            .forUpdate()
            .fetch()
            .map { CanonicalCandidate(it.value1()!!, it.value2()!!, it.value3()!!) }
        if (records.isEmpty()) return
        val canonical = records.first()
        JooqConfiguration.dsl(this)
            .update(WORK_ORDER_RECORDS)
            .set(
                DSL.field("is_canonical", Boolean::class.java),
                DSL.field("id = ?", Boolean::class.java, canonical.recordId),
            )
            .set(DSL.field("catalog_revision"), revision)
            .where(DSL.field("id", Long::class.java).`in`(records.map(CanonicalCandidate::recordId)))
            .execute()
        JooqConfiguration.dsl(this)
            .update(WECHAT_MESSAGES)
            .set(DSL.field("catalog_revision"), revision)
            .where(DSL.field("id", Long::class.java).`in`(records.map(CanonicalCandidate::messageId)))
            .execute()
        JooqConfiguration.dsl(this)
            .update(WORK_ORDER_IMAGES)
            .set(DSL.field("linked_record_id"), canonical.recordId)
            .where(
                DSL.field("linked_record_id", Long::class.java).`in`(records.map(CanonicalCandidate::recordId))
                    .and(DSL.field("linked_record_id", Long::class.java).ne(canonical.recordId)),
            )
            .execute()
        val supportingMessageIds = records.filter { it.recordId != canonical.recordId && it.businessType == "ATTACHMENT_WORK_ORDER" }
            .map(CanonicalCandidate::messageId)
        if (supportingMessageIds.size == 1) {
            JooqConfiguration.dsl(this)
                .update(WORK_ORDER_IMAGES.`as`("image"))
                .set(DSL.field("linked_message_id"), supportingMessageIds.single())
                .where(DSL.field("image.linked_record_id").eq(canonical.recordId))
                .and(DSL.field("image.linked_message_id").isDistinctFrom(supportingMessageIds.single()))
                .execute()
        }
    }

    private fun Connection.hydrateRecords(records: List<WorkOrderRecord>): List<WorkOrderRecord> {
        if (records.isEmpty()) return records
        val recordIds = records.map(WorkOrderRecord::id)
        val people = JooqConfiguration.dsl(this)
            .select(
                DSL.field("record_id", Long::class.java), DSL.field("raw_line", String::class.java),
                DSL.field("person_name", String::class.java), DSL.field("identity_number", String::class.java),
            )
            .from(WORK_ORDER_PEOPLE)
            .where(DSL.field("record_id", Long::class.java).`in`(recordIds))
            .orderBy(DSL.field("record_id"), DSL.field("sequence_number"))
            .fetch()
            .groupBy({ it.value1()!! }, { WorkOrderPerson(it.value2()!!, it.value3(), it.value4()) })
        val vehicles = JooqConfiguration.dsl(this)
            .select(
                DSL.field("record_id", Long::class.java), DSL.field("raw_description", String::class.java),
                DSL.field("raw_plate", String::class.java), DSL.field("normalized_plate", String::class.java),
                DSL.field("vehicle_type", String::class.java),
            )
            .from(WORK_ORDER_VEHICLES)
            .where(DSL.field("record_id", Long::class.java).`in`(recordIds))
            .orderBy(DSL.field("record_id"), DSL.field("sequence_number"))
            .fetch()
            .groupBy({ it.value1()!! }, { WorkOrderVehicle(it.value2(), it.value3(), it.value4(), it.value5()) })
        val images = JooqConfiguration.dsl(this)
            .select(
                DSL.field("linked_record_id", Long::class.java).`as`("linked_record_id"),
                DSL.field("id", Long::class.java).`as`("id"),
                DSL.field("sha256", String::class.java).`as`("sha256"),
                DSL.field("original_content_type", String::class.java).`as`("original_content_type"),
                DSL.field("original_size", Long::class.java).`as`("original_size"),
                DSL.field("preview_size", Long::class.java).`as`("preview_size"),
                DSL.field("thumbnail_size", Long::class.java).`as`("thumbnail_size"),
                DSL.field("availability", String::class.java).`as`("availability"),
                DSL.field("attachment_kind", String::class.java).`as`("attachment_kind"),
                DSL.field("file_name", String::class.java).`as`("file_name"),
                DSL.field("page_count", Int::class.java).`as`("page_count"),
                DSL.field("source_quality", String::class.java).`as`("source_quality"),
            )
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("linked_record_id", Long::class.java).`in`(recordIds))
            .orderBy(DSL.field("linked_record_id"), DSL.field("sent_at"), DSL.field("id"))
            .fetch()
            .groupBy({ it.get("linked_record_id", Long::class.java)!! }, {
                WorkOrderImage(
                    it.get("id", Long::class.java)!!, it.get("sha256", String::class.java), it.get("original_content_type", String::class.java),
                    it.get("original_size", Long::class.java), it.get("preview_size", Long::class.java) != null,
                    it.get("thumbnail_size", Long::class.java) != null, it.get("availability", String::class.java) ?: "UNKNOWN",
                    it.get("attachment_kind", String::class.java), it.get("file_name", String::class.java), it.get("page_count", Int::class.java),
                    it.get("source_quality", String::class.java),
                )
            })
        return records.map { record ->
            record.copy(
                people = people[record.id].orEmpty(),
                vehicles = vehicles[record.id].orEmpty(),
                images = images[record.id].orEmpty(),
            )
        }
    }

    private fun Connection.hydrateMessages(records: List<WechatMessageRecord>): List<WechatMessageRecord> {
        if (records.isEmpty()) return records
        val messageIds = records.map(WechatMessageRecord::id)
        val attachments = JooqConfiguration.dsl(this)
            .select(
                DSL.field("linked_message_id", Long::class.java).`as`("linked_message_id"),
                DSL.field("id", Long::class.java).`as`("id"),
                DSL.field("attachment_kind", String::class.java).`as`("attachment_kind"),
                DSL.field("file_name", String::class.java).`as`("file_name"),
                DSL.field("sha256", String::class.java).`as`("sha256"),
                DSL.field("original_content_type", String::class.java).`as`("original_content_type"),
                DSL.field("original_size", Long::class.java).`as`("original_size"),
                DSL.field("preview_size", Long::class.java).`as`("preview_size"),
                DSL.field("thumbnail_size", Long::class.java).`as`("thumbnail_size"),
                DSL.field("availability", String::class.java).`as`("availability"),
                DSL.field("page_count", Int::class.java).`as`("page_count"),
                DSL.field("source_quality", String::class.java).`as`("source_quality"),
            )
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("linked_message_id", Long::class.java).`in`(messageIds))
            .orderBy(DSL.field("linked_message_id"), DSL.field("sent_at"), DSL.field("id"))
            .fetch()
            .groupBy({ it.get("linked_message_id", Long::class.java)!! }, {
                WorkOrderAttachment(
                    it.get("id", Long::class.java)!!, it.get("attachment_kind", String::class.java), it.get("file_name", String::class.java),
                    it.get("sha256", String::class.java), it.get("original_content_type", String::class.java), it.get("original_size", Long::class.java),
                    it.get("preview_size", Long::class.java) != null, it.get("thumbnail_size", Long::class.java) != null,
                    it.get("availability", String::class.java) ?: "UNKNOWN", it.get("page_count", Int::class.java), it.get("source_quality", String::class.java),
                )
            })
        return records.map { it.copy(attachments = attachments[it.id].orEmpty()) }
    }

    private fun Connection.searchExactOrder(orderNumber: String, limit: Int): List<WorkOrderRecord> =
        baseRecordSelectWithTodayOrderRank()
            .where(DSL.field("r.order_number", String::class.java).eq(orderNumber))
            .and(DSL.field("r.is_canonical", Boolean::class.java).isTrue())
            .orderBy(
                DSL.field("CASE WHEN r.order_year = EXTRACT(YEAR FROM CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Shanghai')::INTEGER THEN 0 ELSE 1 END", Int::class.java),
                DSL.field("r.order_year").desc(),
                DSL.field("m.sent_at").desc(),
                DSL.field("r.id").desc(),
            )
            .limit(limit)
            .fetch()
            .map { readRecord(it, includeRelations = false) }

    private fun Connection.searchExactPlate(plate: String, limit: Int): List<WorkOrderRecord> {
        val pattern = ORDER_NUMBER_PATTERN_SQL
        return baseRecordSelectWithTodayOrderRank()
            .join(WORK_ORDER_VEHICLES.`as`("v")).on(DSL.field("v.record_id", Long::class.java).eq(DSL.field("r.id", Long::class.java)))
            .where(DSL.field("v.normalized_plate", String::class.java).eq(plate))
            .and(DSL.field("r.is_canonical", Boolean::class.java).isTrue())
            .orderBy(
                DSL.field("CASE WHEN r.order_year = EXTRACT(YEAR FROM CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Shanghai')::INTEGER THEN 0 ELSE 1 END", Int::class.java),
                DSL.field("r.order_year").desc(),
                DSL.field("CASE WHEN r.order_number ~ '$pattern' THEN 0 ELSE 1 END", Int::class.java),
                DSL.field("CASE WHEN r.order_number ~ '$pattern' THEN r.order_number::INTEGER END", Int::class.java).desc(),
                DSL.field("m.sent_at").desc(),
                DSL.field("r.id").desc(),
            )
            .limit(limit)
            .fetch()
            .map { readRecord(it, includeRelations = false) }
    }

    private fun Connection.searchByKeyword(contains: String, limit: Int): List<WorkOrderRecord> {
        val pattern = ORDER_NUMBER_PATTERN_SQL
        val candidates = JooqConfiguration.dsl(this)
            .select(DSL.field("id", Long::class.java).`as`("record_id"))
            .from(WORK_ORDER_RECORDS)
            .where(DSL.field("searchable_text", String::class.java).like(contains))
            .union(
                DSL.select(DSL.field("record_id", Long::class.java))
                    .from(WORK_ORDER_VEHICLES)
                    .where(DSL.field("normalized_plate", String::class.java).like(contains)),
            )
            .asTable("candidates")
        val latest = JooqConfiguration.dsl(this)
            .select(DSL.field("r.id", Long::class.java).`as`("id"))
            .from(WORK_ORDER_RECORDS.`as`("r"))
            .join(WECHAT_MESSAGES.`as`("m")).on(DSL.field("m.id", Long::class.java).eq(DSL.field("r.message_id", Long::class.java)))
            .join(candidates).on(DSL.field("candidates.record_id", Long::class.java).eq(DSL.field("r.id", Long::class.java)))
            .where(DSL.field("r.is_canonical", Boolean::class.java).isTrue())
            .asTable("latest")
        return baseRecordSelectWithTodayOrderRank()
            .join(latest).on(DSL.field("latest.id", Long::class.java).eq(DSL.field("r.id", Long::class.java)))
            .orderBy(
                DSL.field("CASE WHEN r.order_year = EXTRACT(YEAR FROM CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Shanghai')::INTEGER THEN 0 ELSE 1 END", Int::class.java),
                DSL.field("r.order_year").desc(),
                DSL.field("CASE WHEN r.order_number ~ '$pattern' THEN 0 ELSE 1 END", Int::class.java),
                DSL.field("CASE WHEN r.order_number ~ '$pattern' THEN r.order_number::INTEGER END", Int::class.java).desc(),
                DSL.field("m.sent_at").desc(),
                DSL.field("r.id").desc(),
            )
            .limit(limit)
            .fetch()
            .map { readRecord(it, includeRelations = false) }
    }

    private fun Connection.searchMessages(
        normalized: String,
        contains: String,
        prefix: String,
        limit: Int,
        offset: Int,
    ): List<org.jooq.Record> {
        val input = JooqConfiguration.dsl(this)
            .select(
                DSL.field("?", String::class.java, normalized.uppercase()).`as`("exact"),
                DSL.field("?", String::class.java, contains.uppercase()).`as`("contains"),
                DSL.field("?", String::class.java, prefix.uppercase()).`as`("prefix"),
            )
            .asTable("input")
        val attachmentMatches = JooqConfiguration.dsl(this)
            .select(
                DSL.field("linked_message_id", Long::class.java).`as`("linked_message_id"),
                DSL.min(DSL.field("CASE WHEN UPPER(COALESCE(file_name, '')) LIKE ? THEN 2 ELSE 3 END", Int::class.java, prefix)).`as`("match_rank"),
            )
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("linked_message_id", Long::class.java).isNotNull)
            .and(DSL.field("UPPER(COALESCE(file_name, '')) LIKE ?", Boolean::class.java, contains).isTrue())
            .groupBy(DSL.field("linked_message_id"))
            .asTable("am")
        // 整段必须自带外层括号：它与可见性条件用 AND 连接，而 AND 优先级高于 OR，
        // 少了括号会让后面的 OR 分支绕过 messageVisibleCondition（已实测多返回 332 条消息）。
        val containsMatch = DSL.field(
            "(m.normalized_content LIKE {0} OR UPPER(COALESCE(m.sender_display, '')) LIKE {0} OR UPPER(COALESCE(m.sender_group_nickname, '')) LIKE {0} OR UPPER(COALESCE(ps.display_alias, '')) LIKE {0} OR UPPER(s.display_name) LIKE {0} OR am.linked_message_id IS NOT NULL)",
            Boolean::class.java,
            contains.uppercase(),
        ).isTrue()
        val rank = DSL.field(
            """CASE WHEN m.normalized_content = {0} THEN 0
                WHEN UPPER(COALESCE(ps.display_alias, m.sender_group_nickname, m.sender_display, '')) = {0} OR UPPER(s.display_name) = {0} THEN 1
                WHEN m.normalized_content LIKE {1}
                     OR UPPER(COALESCE(m.sender_display, '')) LIKE {1}
                     OR UPPER(COALESCE(m.sender_group_nickname, '')) LIKE {1}
                     OR UPPER(COALESCE(ps.display_alias, '')) LIKE {1}
                     OR UPPER(s.display_name) LIKE {1}
                     OR am.match_rank = 2 THEN 2
                ELSE 3 END""",
            Int::class.java,
            normalized.uppercase(),
            prefix.uppercase(),
        )
        @Suppress("UNCHECKED_CAST")
        val base = messageRecordSelect() as org.jooq.SelectJoinStep<org.jooq.Record>
        return base
            .leftJoin(attachmentMatches).on(DSL.field("am.linked_message_id", Long::class.java).eq(DSL.field("m.id", Long::class.java)))
            .crossJoin(input)
            .where(messageVisibleCondition())
            .and(containsMatch)
            .orderBy(rank, DSL.field("m.sent_at").desc(), DSL.field("m.id").desc())
            .limit(limit)
            .offset(offset)
            .fetch()
    }

    private fun Connection.baseRecordSelectWithTodayOrderRank(): org.jooq.SelectOnConditionStep<org.jooq.Record> =
        baseRecordSelect() as org.jooq.SelectOnConditionStep<org.jooq.Record>

    private fun Connection.readRecord(result: org.jooq.Record, includeRelations: Boolean = true): WorkOrderRecord {
        val recordId = result.get("record_id", Long::class.java)!!
        val people = if (includeRelations) JooqConfiguration.dsl(this)
            .select(
                DSL.field("raw_line", String::class.java),
                DSL.field("person_name", String::class.java),
                DSL.field("identity_number", String::class.java),
            )
            .from(WORK_ORDER_PEOPLE)
            .where(DSL.field("record_id", Long::class.java).eq(recordId))
            .orderBy(DSL.field("sequence_number"))
            .fetch()
            .map { WorkOrderPerson(it.value1()!!, it.value2(), it.value3()) } else emptyList()
        val images = if (includeRelations) JooqConfiguration.dsl(this)
            .select(
                DSL.field("id", Long::class.java).`as`("id"),
                DSL.field("sha256", String::class.java).`as`("sha256"),
                DSL.field("original_content_type", String::class.java).`as`("original_content_type"),
                DSL.field("original_size", Long::class.java).`as`("original_size"),
                DSL.field("preview_size", Long::class.java).`as`("preview_size"),
                DSL.field("thumbnail_size", Long::class.java).`as`("thumbnail_size"),
                DSL.field("availability", String::class.java).`as`("availability"),
                DSL.field("attachment_kind", String::class.java).`as`("attachment_kind"),
                DSL.field("file_name", String::class.java).`as`("file_name"),
                DSL.field("page_count", Int::class.java).`as`("page_count"),
                DSL.field("source_quality", String::class.java).`as`("source_quality"),
            )
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("linked_record_id", Long::class.java).eq(recordId))
            .orderBy(DSL.field("sent_at"), DSL.field("id"))
            .fetch()
            .map {
            WorkOrderImage(
                id = it.get("id", Long::class.java)!!,
                sha256 = it.get("sha256", String::class.java),
                contentType = it.get("original_content_type", String::class.java),
                originalSize = it.get("original_size", Long::class.java),
                previewAvailable = it.get("preview_size", Long::class.java) != null,
                thumbnailAvailable = it.get("thumbnail_size", Long::class.java) != null,
                availability = it.get("availability", String::class.java) ?: "UNKNOWN",
                kind = it.get("attachment_kind", String::class.java),
                fileName = it.get("file_name", String::class.java),
                pageCount = it.get("page_count", Int::class.java),
                sourceQuality = it.get("source_quality", String::class.java),
            )
        } else emptyList()
        val vehicles = if (includeRelations) JooqConfiguration.dsl(this)
            .select(
                DSL.field("raw_description", String::class.java),
                DSL.field("raw_plate", String::class.java),
                DSL.field("normalized_plate", String::class.java),
                DSL.field("vehicle_type", String::class.java),
            )
            .from(WORK_ORDER_VEHICLES)
            .where(DSL.field("record_id", Long::class.java).eq(recordId))
            .orderBy(DSL.field("sequence_number"))
            .fetch()
            .map { WorkOrderVehicle(it.value1(), it.value2(), it.value3(), it.value4()) } else emptyList()
        val sentAt = result.get("sent_at", Timestamp::class.java)!!.toInstant()
        return WorkOrderRecord(
            id = recordId,
            orderNumber = result.get("order_number", String::class.java),
            rawPlate = result.get("raw_plate", String::class.java),
            normalizedPlate = result.get("normalized_plate", String::class.java),
            vehicleType = result.get("vehicle_type", String::class.java),
            declaredPeople = result.get("declared_people", Int::class.java),
            rawValidTime = result.get("raw_valid_time", String::class.java),
            location = result.get("location", String::class.java),
            verificationMethod = result.get("verification_method", String::class.java),
            reason = result.get("reason", String::class.java),
            remarks = result.get("remarks", String::class.java),
            status = result.get("status", String::class.java)!!,
            parseQuality = result.get("parse_quality", String::class.java)!!,
            orderYear = result.get("order_year", Int::class.java) ?: sentAt.atZone(BEIJING_ZONE_ID).year,
            catalogRevision = result.get("catalog_revision", Long::class.java)!!,
            rawContent = result.get("raw_content", String::class.java),
            sentAt = sentAt,
            sourceKey = result.get("source_key", String::class.java)!!,
            sourceName = result.get("source_name", String::class.java)!!,
            senderUsername = result.get("sender_username", String::class.java),
            senderDisplay = result.get("sender_display", String::class.java),
            senderGroupNickname = result.get("sender_group_nickname", String::class.java),
            people = people,
            images = images,
            vehicles = vehicles,
            passageSenderAlias = result.get("display_alias", String::class.java),
            displayName = resolveWechatSenderDisplayName(
                result.get("display_alias", String::class.java),
                result.get("sender_group_nickname", String::class.java),
                result.get("sender_display", String::class.java),
                result.get("sender_username", String::class.java),
            ),
        )
    }

    private fun Connection.readMessage(
        result: org.jooq.Record,
        normalizedKeyword: String,
        includeAttachments: Boolean = true,
    ): WechatMessageRecord {
        val messageId = result.get("message_id", Long::class.java)!!
        val rawContent = result.get("raw_content", String::class.java) ?: ""
        val plates = WorkOrderParser.extractPlateNumbers(rawContent)
        val displayName = resolveWechatSenderDisplayName(
            result.get("display_alias", String::class.java),
            result.get("sender_group_nickname", String::class.java),
            result.get("sender_display", String::class.java),
            result.get("sender_username", String::class.java),
        )
        val attachments = if (includeAttachments) JooqConfiguration.dsl(this)
            .select(
                DSL.field("id", Long::class.java).`as`("id"),
                DSL.field("attachment_kind", String::class.java).`as`("attachment_kind"),
                DSL.field("file_name", String::class.java).`as`("file_name"),
                DSL.field("sha256", String::class.java).`as`("sha256"),
                DSL.field("original_content_type", String::class.java).`as`("original_content_type"),
                DSL.field("original_size", Long::class.java).`as`("original_size"),
                DSL.field("preview_size", Long::class.java).`as`("preview_size"),
                DSL.field("thumbnail_size", Long::class.java).`as`("thumbnail_size"),
                DSL.field("availability", String::class.java).`as`("availability"),
                DSL.field("page_count", Int::class.java).`as`("page_count"),
                DSL.field("source_quality", String::class.java).`as`("source_quality"),
            )
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("linked_message_id", Long::class.java).eq(messageId))
            .orderBy(DSL.field("sent_at"), DSL.field("id"))
            .fetch()
            .map {
            WorkOrderAttachment(
                id = it.get("id", Long::class.java)!!, kind = it.get("attachment_kind", String::class.java),
                fileName = it.get("file_name", String::class.java), sha256 = it.get("sha256", String::class.java),
                contentType = it.get("original_content_type", String::class.java), originalSize = it.get("original_size", Long::class.java),
                previewAvailable = it.get("preview_size", Long::class.java) != null,
                thumbnailAvailable = it.get("thumbnail_size", Long::class.java) != null,
                availability = it.get("availability", String::class.java) ?: "UNKNOWN",
                pageCount = it.get("page_count", Int::class.java), sourceQuality = it.get("source_quality", String::class.java),
            )
        } else emptyList()
        return WechatMessageRecord(
            id = messageId,
            businessType = result.get("business_type", String::class.java)!!,
            rawContent = rawContent,
            matchedSnippet = matchingSnippet(rawContent, normalizedKeyword),
            sentAt = result.get("sent_at", Timestamp::class.java)!!.toInstant(),
            sourceKey = result.get("source_key", String::class.java)!!,
            sourceName = result.get("source_name", String::class.java)!!,
            senderUsername = result.get("sender_username", String::class.java),
            senderDisplay = result.get("sender_display", String::class.java),
            senderGroupNickname = result.get("sender_group_nickname", String::class.java),
            passageSenderAlias = result.get("display_alias", String::class.java),
            displayName = displayName,
            plateNumbers = plates,
            attachments = attachments,
            catalogRevision = result.get("catalog_revision", Long::class.java)!!,
        )
    }

    private fun Connection.isPassageSenderEnabled(senderUsername: String?): Boolean {
        if (senderUsername.isNullOrBlank()) return false
        val enabled = JooqConfiguration.dsl(this).select(DSL.field("enabled", Boolean::class.java))
            .from(WECHAT_PASSAGE_SENDERS).where(DSL.field("sender_username").eq(senderUsername))
            .fetchOne(0, Boolean::class.java) ?: false
        return enabled
    }

    private fun Connection.queryMetadataOnlyAttachments(sourceId: Long, from: Instant, to: Instant): List<String> =
        JooqConfiguration.dsl(this)
            .select(DSL.field("local_attachment_id", String::class.java))
            .from(WORK_ORDER_IMAGES)
            .where(DSL.field("source_id").eq(sourceId))
            .and(DSL.field("sent_at").ge(Timestamp.from(from)))
            .and(DSL.field("sent_at").lt(Timestamp.from(to)))
            .and(DSL.field("availability").`in`("METADATA_ONLY", "THUMBNAIL_ONLY"))
            .orderBy(DSL.field("sent_at"), DSL.field("id"))
            .fetch(0, String::class.java)

    private fun Connection.ensureSyncRun(syncRunId: UUID) {
        JooqConfiguration.dsl(this)
            .insertInto(WECHAT_SYNC_RUNS)
            .columns(DSL.field("sync_run_id"), DSL.field("collector_instance_id"))
            .values(syncRunId, "unknown")
            .onConflict(DSL.field("sync_run_id"))
            .doNothing()
            .execute()
    }

    private fun Connection.findSyncBatch(batchId: UUID): WorkOrderIngestResult? =
        JooqConfiguration.dsl(this)
            .select(
                DSL.field("accepted_count", Int::class.java),
                DSL.field("status", String::class.java),
                DSL.field("to_timestamp", Long::class.java),
                DSL.field("to_local_message_id", String::class.java),
            )
            .from(WECHAT_SYNC_BATCHES)
            .where(DSL.field("batch_id").eq(batchId))
            .fetchOne()
            ?.let { result ->
                WorkOrderIngestResult(
                    inserted = 0,
                    duplicate = result.value1() ?: 0,
                    catalogVersion = catalogRevision(),
                    batchId = batchId.toString(),
                    acceptedThroughTimestamp = result.value3(),
                    acceptedThroughLocalMessageId = result.value4(),
                )
            }

    private fun Connection.recordSyncBatch(
        batch: WorkOrderMessageBatch,
        sourceId: Long,
        batchId: UUID,
        syncRunId: UUID,
        acceptedCount: Int,
        last: WorkOrderIncomingMessage,
    ) {
        JooqConfiguration.dsl(this)
            .insertInto(WECHAT_SYNC_BATCHES)
            .columns(
                DSL.field("batch_id"), DSL.field("sync_run_id"), DSL.field("source_id"),
                DSL.field("from_timestamp"), DSL.field("from_local_message_id"),
                DSL.field("to_timestamp"), DSL.field("to_local_message_id"),
                DSL.field("message_count"), DSL.field("batch_sha256"), DSL.field("accepted_count"),
                DSL.field("status"), DSL.field("confirmed_at"),
            )
            .values(
                batchId, syncRunId, sourceId,
                batch.fromTimestamp, batch.fromLocalMessageId,
                batch.toTimestamp ?: last.sentAt.epochSecond,
                batch.toLocalMessageId ?: last.localMessageId,
                batch.messageCount ?: batch.messages.size,
                batch.batchSha256 ?: batchDigest(batch.messages),
                acceptedCount,
                "ACCEPTED", DSL.currentTimestamp(),
            )
            .onConflict(DSL.field("batch_id"))
            .doNothing()
            .execute()
        JooqConfiguration.dsl(this)
            .insertInto(WECHAT_SYNC_WATERMARKS)
            .columns(
                DSL.field("source_id"), DSL.field("accepted_timestamp"),
                DSL.field("accepted_local_message_id"), DSL.field("accepted_message_count"),
                DSL.field("last_batch_id"),
            )
            .values(sourceId, last.sentAt.epochSecond, last.localMessageId, acceptedCount, batchId)
            .onConflict(DSL.field("source_id"))
            .doUpdate()
            .set(
                DSL.field("accepted_timestamp", Long::class.java),
                DSL.greatest(
                    DSL.field("wechat_sync_watermarks.accepted_timestamp", Long::class.java),
                    DSL.field("excluded.accepted_timestamp", Long::class.java),
                ),
            )
            .set(
                DSL.field("accepted_local_message_id", String::class.java),
                DSL.`when`(
                    DSL.field("excluded.accepted_timestamp", Long::class.java)
                        .ge(DSL.field("wechat_sync_watermarks.accepted_timestamp", Long::class.java)),
                    DSL.field("excluded.accepted_local_message_id", String::class.java),
                ).otherwise(DSL.field("wechat_sync_watermarks.accepted_local_message_id", String::class.java)),
            )
            .set(
                DSL.field("accepted_message_count", Long::class.java),
                DSL.field("wechat_sync_watermarks.accepted_message_count", Long::class.java)
                    .plus(DSL.field("excluded.accepted_message_count", Long::class.java)),
            )
            .set(
                DSL.field("last_batch_id", java.util.UUID::class.java),
                DSL.field("excluded.last_batch_id", java.util.UUID::class.java),
            )
            .set(DSL.field("updated_at"), DSL.currentTimestamp())
            .execute()
    }

    private fun batchDigest(messages: List<WorkOrderIncomingMessage>): String {
        val canonical = messages.sortedWith(compareBy<WorkOrderIncomingMessage> { it.sentAt }.thenBy { it.localMessageId })
            .joinToString("\n") { "${it.localMessageId}\u0000${it.sentAt.epochSecond}\u0000${it.contentFingerprint}" }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun Connection.upsertSourceReturning(sourceKey: String, sourceName: String): Long =
        JooqConfiguration.dsl(this)
            .insertInto(WECHAT_SOURCES)
            .columns(DSL.field("source_key"), DSL.field("display_name"))
            .values(sourceKey, sourceName)
            .onConflict(DSL.field("source_key"))
            .doUpdate()
            .set(DSL.field("display_name"), sourceName)
            .returning(DSL.field("id"))
            .fetchOne(0, Long::class.java)!!

    private fun Connection.insertMessage(
        sourceId: Long,
        message: WorkOrderIncomingMessage,
        businessType: String,
        normalizedContent: String,
        referencedOrderNumber: String?,
        referencedOrderYear: Int?,
    ): Long? = JooqConfiguration.dsl(this)
        .insertInto(WECHAT_MESSAGES)
        .columns(
            DSL.field("source_id"), DSL.field("local_message_id"), DSL.field("sender_username"),
            DSL.field("sender_display"), DSL.field("sender_group_nickname"), DSL.field("message_type"),
            DSL.field("raw_content"), DSL.field("sent_at"), DSL.field("content_fingerprint"),
            DSL.field("normalized_content"), DSL.field("business_type"),
            DSL.field("referenced_order_number"), DSL.field("referenced_order_year"), DSL.field("catalog_revision"),
        )
        .values(
            sourceId, message.localMessageId, message.senderUsername,
            message.senderDisplay, message.senderGroupNickname, "TEXT",
            message.rawContent, Timestamp.from(message.sentAt), message.contentFingerprint,
            normalizedContent, businessType,
            referencedOrderNumber, referencedOrderYear, 0,
        )
        .onConflict(DSL.field("source_id"), DSL.field("local_message_id"))
        .doNothing()
        .returning(DSL.field("id"))
        .fetchOne(0, Long::class.java)

    private fun Connection.enrichMessageSender(sourceId: Long, message: WorkOrderIncomingMessage) {
        val existingRow = JooqConfiguration.dsl(this)
            .select(
                DSL.field("id", Long::class.java),
                DSL.field("sender_username", String::class.java),
                DSL.field("sender_display", String::class.java),
                DSL.field("sender_group_nickname", String::class.java),
            )
            .from(WECHAT_MESSAGES)
            .where(DSL.field("source_id").eq(sourceId).and(DSL.field("local_message_id").eq(message.localMessageId)))
            .forUpdate()
            .fetchOne() ?: return
        val existing = ExistingMessageSender(
            existingRow.value1()!!, existingRow.value2(), existingRow.value3(), existingRow.value4(),
        )
        val senderUsername = message.senderUsername?.takeIf(String::isNotBlank) ?: existing.senderUsername
        val senderDisplay = message.senderDisplay?.takeIf(String::isNotBlank) ?: existing.senderDisplay
        val senderGroupNickname = message.senderGroupNickname?.takeIf(String::isNotBlank) ?: existing.senderGroupNickname
        if (senderUsername == existing.senderUsername && senderDisplay == existing.senderDisplay && senderGroupNickname == existing.senderGroupNickname) return
        val revision = nextCatalogRevision()
        JooqConfiguration.dsl(this)
            .update(WECHAT_MESSAGES)
            .set(DSL.field("sender_username"), senderUsername)
            .set(DSL.field("sender_display"), senderDisplay)
            .set(DSL.field("sender_group_nickname"), senderGroupNickname)
            .set(DSL.field("catalog_revision"), revision)
            .where(DSL.field("id").eq(existing.id))
            .execute()
    }

    private fun Connection.passageSender(senderUsername: String): ExistingPassageSender? =
        JooqConfiguration.dsl(this)
            .select(
                DSL.field("display_alias", String::class.java),
                DSL.field("enabled", Boolean::class.java),
            )
            .from(WECHAT_PASSAGE_SENDERS)
            .where(DSL.field("sender_username").eq(senderUsername))
            .forUpdate()
            .fetchOne()
            ?.let { ExistingPassageSender(it.value1()!!, it.value2()!!) }

    private fun Connection.refreshPassageSenderCatalog(senderUsername: String, enabled: Boolean) {
        val messages = JooqConfiguration.dsl(this)
            .select(DSL.field("id", Long::class.java), DSL.field("raw_content", String::class.java))
            .from(WECHAT_MESSAGES)
            .where(DSL.field("sender_username").eq(senderUsername))
            .orderBy(DSL.field("id"))
            .forUpdate()
            .fetch()
            .map { PassageSenderMessage(it.value1()!!, it.value2() ?: "") }
        if (messages.isEmpty()) return
        val revision = nextCatalogRevision()
        messages.forEach { message ->
            val parsed = WorkOrderParser.parse(message.rawContent)
            JooqConfiguration.dsl(this)
                .update(WECHAT_MESSAGES)
                .set(WECHAT_MESSAGES.BUSINESS_TYPE, WorkOrderParser.classify(parsed, message.rawContent, enabled))
                .set(WECHAT_MESSAGES.CATALOG_REVISION, revision)
                .where(WECHAT_MESSAGES.ID.eq(message.id))
                .execute()
        }
        val messageIds = messages.map(PassageSenderMessage::id)
        JooqConfiguration.dsl(this)
            .update(WORK_ORDER_RECORDS)
            .set(WORK_ORDER_RECORDS.CATALOG_REVISION, revision)
            .where(WORK_ORDER_RECORDS.MESSAGE_ID.`in`(messageIds))
            .execute()
        val groups = JooqConfiguration.dsl(this)
            .selectDistinct(
                DSL.field("m.source_id", Long::class.java),
                DSL.field("r.order_year", Int::class.java),
                DSL.field("r.order_number", String::class.java),
            )
            .from(WORK_ORDER_RECORDS.`as`("r"))
            .join(WECHAT_MESSAGES.`as`("m"))
            .on(DSL.field("m.id").eq(DSL.field("r.message_id")))
            .where(DSL.field("r.message_id", Long::class.java).`in`(messageIds))
            .and(DSL.field("r.order_year").isNotNull)
            .and(DSL.field("r.order_number").isNotNull)
            .fetch()
            .map { Triple(it.value1()!!, it.value2()!!, it.value3()!!) }
        groups.forEach { (sourceId, orderYear, orderNumber) ->
            recomputeCanonicalGroup(sourceId, orderYear, orderNumber, revision)
        }
    }

    private fun Connection.nextCatalogRevision(): Long =
        JooqConfiguration.dsl(this)
            .update(WORK_ORDER_CATALOG_STATE)
            .set(
                WORK_ORDER_CATALOG_STATE.REVISION,
                WORK_ORDER_CATALOG_STATE.REVISION.plus(1L),
            )
            .where(WORK_ORDER_CATALOG_STATE.ID.eq(1))
            .returningResult(WORK_ORDER_CATALOG_STATE.REVISION)
            .fetchOne(WORK_ORDER_CATALOG_STATE.REVISION) ?: error("无法更新目录版本")

    private fun Connection.catalogRevision(): Long =
        JooqConfiguration.dsl(this)
            .select(DSL.field("revision", Long::class.java))
            .from(WORK_ORDER_CATALOG_STATE)
            .where(DSL.field("id").eq(1))
            .fetchOne(0, Long::class.java) ?: error("无法读取目录版本")

    private fun <T> transaction(block: (Connection) -> T): T = JooqConfiguration.transaction(dataSource, block)

    private fun requireKnownSource(sourceKey: String, sourceName: String) {
        require(KNOWN_SOURCES[sourceKey] == sourceName) { "微信采集来源不在允许范围内" }
    }

    private fun readIssues(records: List<org.jooq.Record>): List<WechatSyncIssue> = records.map { result ->
        WechatSyncIssue(
            type = result.get("issue_type", String::class.java)!!,
            recordId = result.get("record_id", Long::class.java),
            imageId = result.get("image_id", Long::class.java),
            sourceName = result.get("display_name", String::class.java)!!,
            sentAt = result.get("sent_at", Timestamp::class.java)!!.toInstant(),
            summary = result.get("summary", String::class.java)!!,
            attachmentKind = result.get("attachment_kind", String::class.java),
            fileName = result.get("file_name", String::class.java),
            pageCount = result.get("page_count", Int::class.java),
            sha256 = result.get("sha256", String::class.java),
            sourceQuality = result.get("source_quality", String::class.java) ?: "UNKNOWN",
            availability = result.get("availability", String::class.java) ?: "UNKNOWN",
        )
    }

    private fun Connection.attachmentCandidates(attachmentId: Long): List<WechatAttachmentCandidate> =
        JooqConfiguration.dsl(this).select(
                DSL.field("r.id", Long::class.java),
                DSL.field("r.order_number", String::class.java),
                DSL.field("m.sent_at", Timestamp::class.java),
                DSL.field("LEFT(m.raw_content, 160)", String::class.java),
            )
            .from(WORK_ORDER_IMAGES.`as`("i"))
            .join(WECHAT_MESSAGES.`as`("m")).on(
                DSL.field("m.source_id", Long::class.java).eq(DSL.field("i.source_id", Long::class.java))
                    .and(DSL.field("m.sender_username", String::class.java).eq(DSL.field("i.sender_username", String::class.java)))
                    .and(
                        DSL.field("m.sent_at", Timestamp::class.java).between(
                            DSL.field("i.sent_at - INTERVAL '2 minutes'", Timestamp::class.java),
                        ).and(DSL.field("i.sent_at + INTERVAL '2 minutes'", Timestamp::class.java)),
                    ),
            )
            .join(WORK_ORDER_RECORDS.`as`("r")).on(DSL.field("r.message_id", Long::class.java).eq(DSL.field("m.id", Long::class.java)))
            .where(DSL.field("i.id", Long::class.java).eq(attachmentId))
            .orderBy(
                DSL.field("ABS(EXTRACT(EPOCH FROM (m.sent_at - i.sent_at)))", java.math.BigDecimal::class.java).asc(),
                DSL.field("m.sent_at").desc(),
                DSL.field("r.id").desc(),
            )
            .limit(10)
            .fetch()
            .map {
                WechatAttachmentCandidate(
                    it.get(0, Long::class.java)!!,
                    it.get(1, String::class.java),
                    it.get(2, Timestamp::class.java).toInstant(),
                    it.get(3, String::class.java),
                )
            }

    private fun variantColumns(variant: String): VariantColumnSpec = when (variant) {
        "thumbnail" -> VariantColumnSpec("thumbnail_path", DSL.field("'image/webp'", String::class.java), "thumbnail_size")
        "preview" -> VariantColumnSpec("preview_path", DSL.field("'image/webp'", String::class.java), "preview_size")
        "original" -> VariantColumnSpec("original_path", DSL.field("original_content_type", String::class.java), "original_size")
        else -> throw IllegalArgumentException("附件规格无效")
    }

    private data class VariantColumnSpec(
        val pathField: String,
        val contentTypeField: org.jooq.Field<String?>,
        val sizeField: String,
    )


    /**
     * 工单记录的 DSL 基础查询，等价于历史 `BASE_SELECT` 常量：
     * 与 [readRecord] 的 `result.get("列名", ...)` 读取保持一致（每列都带别名）。
     */
    private fun Connection.baseRecordSelect(): org.jooq.SelectOnConditionStep<*> =
        JooqConfiguration.dsl(this)
            .select(
                DSL.field("r.id", Long::class.java).`as`("record_id"),
                DSL.field("r.order_number", String::class.java).`as`("order_number"),
                DSL.field("r.raw_plate", String::class.java).`as`("raw_plate"),
                DSL.field("r.normalized_plate", String::class.java).`as`("normalized_plate"),
                DSL.field("r.vehicle_type", String::class.java).`as`("vehicle_type"),
                DSL.field("r.declared_people", Int::class.java).`as`("declared_people"),
                DSL.field("r.raw_valid_time", String::class.java).`as`("raw_valid_time"),
                DSL.field("r.location", String::class.java).`as`("location"),
                DSL.field("r.verification_method", String::class.java).`as`("verification_method"),
                DSL.field("r.reason", String::class.java).`as`("reason"),
                DSL.field("r.remarks", String::class.java).`as`("remarks"),
                DSL.field("r.status", String::class.java).`as`("status"),
                DSL.field("r.parse_quality", String::class.java).`as`("parse_quality"),
                DSL.field("r.order_year", Int::class.java).`as`("order_year"),
                DSL.field("r.catalog_revision", Long::class.java).`as`("catalog_revision"),
                DSL.field("m.raw_content", String::class.java).`as`("raw_content"),
                DSL.field("m.sent_at", Timestamp::class.java).`as`("sent_at"),
                DSL.field("m.sender_username", String::class.java).`as`("sender_username"),
                DSL.field("m.sender_display", String::class.java).`as`("sender_display"),
                DSL.field("m.sender_group_nickname", String::class.java).`as`("sender_group_nickname"),
                DSL.field("s.source_key", String::class.java).`as`("source_key"),
                DSL.field("s.display_name", String::class.java).`as`("source_name"),
                DSL.field("ps.display_alias", String::class.java).`as`("display_alias"),
            )
            .from(WORK_ORDER_RECORDS.`as`("r"))
            .join(WECHAT_MESSAGES.`as`("m")).on(DSL.field("m.id").eq(DSL.field("r.message_id")))
            .join(WECHAT_SOURCES.`as`("s")).on(DSL.field("s.id").eq(DSL.field("m.source_id")))
            .leftJoin(WECHAT_PASSAGE_SENDERS.`as`("ps"))
            .on(DSL.field("ps.sender_username").eq(DSL.field("m.sender_username")).and(DSL.field("ps.enabled").eq(true)))

    /**
     * 微信消息可见性条件，等价于历史 `MESSAGE_VISIBLE_PREDICATE`。
     */
    private fun Connection.messageVisibleCondition(): org.jooq.Condition {
        val visibleRecord = DSL.selectOne()
            .from(WORK_ORDER_RECORDS.`as`("visible_record"))
            .where(DSL.field("visible_record.message_id").eq(DSL.field("m.id")))
            .and(DSL.field("visible_record.is_canonical").eq(false))
        return DSL.field("m.business_type").`in`("PASSAGE_MESSAGE", "GENERAL_MESSAGE")
            .or(DSL.field("m.business_type").eq("ATTACHMENT_WORK_ORDER").andExists(visibleRecord))
    }

    /**
     * 微信消息的 DSL 基础查询，等价于历史 `MESSAGE_BASE_SELECT` 常量。
     */
    private fun Connection.messageRecordSelect(): org.jooq.SelectOnConditionStep<*> =
        JooqConfiguration.dsl(this)
            .select(
                DSL.field("m.id", Long::class.java).`as`("message_id"),
                DSL.field("m.business_type", String::class.java).`as`("business_type"),
                DSL.field("m.raw_content", String::class.java).`as`("raw_content"),
                DSL.field("m.sent_at", Timestamp::class.java).`as`("sent_at"),
                DSL.field("m.sender_username", String::class.java).`as`("sender_username"),
                DSL.field("m.catalog_revision", Long::class.java).`as`("catalog_revision"),
                DSL.field("m.sender_display", String::class.java).`as`("sender_display"),
                DSL.field("m.sender_group_nickname", String::class.java).`as`("sender_group_nickname"),
                DSL.field("s.source_key", String::class.java).`as`("source_key"),
                DSL.field("s.display_name", String::class.java).`as`("source_name"),
                DSL.field("ps.display_alias", String::class.java).`as`("display_alias"),
            )
            .from(WECHAT_MESSAGES.`as`("m"))
            .join(WECHAT_SOURCES.`as`("s")).on(DSL.field("s.id").eq(DSL.field("m.source_id")))
            .leftJoin(WECHAT_PASSAGE_SENDERS.`as`("ps"))
            .on(DSL.field("ps.sender_username").eq(DSL.field("m.sender_username")).and(DSL.field("ps.enabled").eq(true)))

    /**
     * 历史 SQL 常量（保留给尚未迁移的查询使用），迁移完成后删除。
     */
    private companion object {
        const val DEFAULT_SEARCH_RESULT_LIMIT = 8
        val BEIJING_ZONE_ID: ZoneId = ZoneId.of("Asia/Shanghai")
        val KNOWN_SOURCES = mapOf(
            "44367002464@chatroom" to "票务中心工作群",
            "31463879194@chatroom" to "贾登峪车道口",
            "20546602068@chatroom" to "2026车单子接收群",
        )
        val WORK_ORDER_NUMBER_PATTERN = Regex("^(0[1-9]|1[0-2])(0[1-9]|[12][0-9]|3[01])[0-9]{3}$")
        const val ORDER_NUMBER_PATTERN_SQL = "^(0[1-9]|1[0-2])(0[1-9]|[12][0-9]|3[01])[0-9]{3}$"
        const val MINIMUM_TRIGRAM_QUERY_LENGTH = 3
    }
}

private fun matchingSnippet(rawContent: String, normalizedKeyword: String): String {
    if (rawContent.length <= 240) return rawContent
    if (normalizedKeyword.isBlank()) return rawContent.take(240)
    val directIndex = rawContent.indexOf(normalizedKeyword, ignoreCase = true)
    if (directIndex < 0) return rawContent.take(240)
    val start = (directIndex - 80).coerceAtLeast(0)
    val end = (directIndex + normalizedKeyword.length + 160).coerceAtMost(rawContent.length)
    return rawContent.substring(start, end)
}

internal data class WorkOrderMessageBatch(
    val batchId: String?,
    val syncRunId: String?,
    val sourceKey: String,
    val sourceName: String,
    val fromTimestamp: Long,
    val fromLocalMessageId: String,
    val toTimestamp: Long?,
    val toLocalMessageId: String?,
    val messageCount: Int?,
    val batchSha256: String?,
    val messages: List<WorkOrderIncomingMessage>,
)
internal data class WechatReconcile(
    val sourceKey: String,
    val from: Instant,
    val to: Instant,
    val localCount: Int,
    val localDigest: String,
    val localMessageIds: List<String>,
)
internal data class WechatReconcileResult(
    val sourceKey: String,
    val serverCount: Int,
    val countMatch: Boolean,
    val digestMatch: Boolean,
    val missingLocalMessageIds: List<String>,
    val duplicateCandidates: List<String>,
    val missingAttachments: List<String>,
    val metadataOnlyAttachments: List<String>,
) {
    companion object {
        fun empty(sourceKey: String) = WechatReconcileResult(sourceKey, 0, false, false, emptyList(), emptyList(), emptyList(), emptyList())
    }
}
internal data class WorkOrderIncomingMessage(
    val localMessageId: String,
    val senderUsername: String?,
    val senderDisplay: String?,
    val senderGroupNickname: String?,
    val rawContent: String,
    val sentAt: Instant,
    val contentFingerprint: String,
) {
    fun validate() {
        require(localMessageId.isNotBlank() && localMessageId.length <= 128) { "微信消息标识无效" }
        require(rawContent.isNotBlank() && rawContent.length <= 100_000) { "微信消息正文无效" }
        require(contentFingerprint.matches(Regex("[0-9a-fA-F]{64}"))) { "微信消息摘要无效" }
    }
}
internal data class WorkOrderHeartbeat(val sourceKey: String, val sourceName: String, val status: String, val latestMessageAt: Instant?, val backlogCount: Int, val errorCode: String?)
internal data class WorkOrderIngestResult(
    val inserted: Int,
    val duplicate: Int,
    val catalogVersion: Long,
    val batchId: String? = null,
    val acceptedThroughTimestamp: Long? = null,
    val acceptedThroughLocalMessageId: String? = null,
)
internal data class CatalogTombstone(val entityId: Long, val operation: String)
private data class CatalogChange(val revision: Long, val entityId: Long, val operation: String)
private data class CanonicalCandidate(val recordId: Long, val messageId: Long, val businessType: String)
private data class CorrectedRecordGroup(
    val rawContent: String,
    val sourceId: Long,
    val messageId: Long,
    val orderYear: Int?,
    val orderNumber: String?,
    val sentYear: Int,
)
private data class ExistingMessageSender(
    val id: Long,
    val senderUsername: String?,
    val senderDisplay: String?,
    val senderGroupNickname: String?,
)
internal data class WorkOrderChangePage(
    val catalogVersion: Long,
    val nextVersion: Long,
    val nextId: Long,
    val hasMore: Boolean,
    val records: List<WorkOrderRecord>,
    val tombstones: List<CatalogTombstone>,
    val fullSyncRequired: Boolean,
)
internal data class WorkOrderFullCatalogPage(val catalogVersion: Long, val records: List<WorkOrderRecord>, val hasMore: Boolean)
internal data class WorkOrderRecord(
    val id: Long, val orderNumber: String?, val rawPlate: String?, val normalizedPlate: String?, val vehicleType: String?,
    val declaredPeople: Int?, val rawValidTime: String?, val location: String?, val verificationMethod: String?, val reason: String?,
    val remarks: String?, val status: String, val parseQuality: String, val orderYear: Int, val catalogRevision: Long, val rawContent: String,
    val sentAt: Instant, val sourceKey: String, val sourceName: String, val senderUsername: String?, val senderDisplay: String?,
    val senderGroupNickname: String?, val people: List<WorkOrderPerson>, val images: List<WorkOrderImage>,
    val vehicles: List<WorkOrderVehicle>, val displayName: String? = null, val passageSenderAlias: String? = null,
)
internal data class WorkOrderPerson(val rawLine: String, val name: String?, val identityNumber: String?)
internal data class WorkOrderVehicle(val rawDescription: String, val rawPlate: String, val normalizedPlate: String, val vehicleType: String?)
internal data class WorkOrderImage(
    val id: Long, val sha256: String?, val contentType: String?, val originalSize: Long?, val previewAvailable: Boolean,
    val thumbnailAvailable: Boolean, val availability: String, val kind: String = "IMAGE", val fileName: String? = null,
    val pageCount: Int? = null, val sourceQuality: String = "UNKNOWN",
)
internal data class WorkOrderAttachment(
    val id: Long, val kind: String, val fileName: String?, val sha256: String?, val contentType: String?,
    val originalSize: Long?, val previewAvailable: Boolean, val thumbnailAvailable: Boolean, val availability: String,
    val pageCount: Int?, val sourceQuality: String = "UNKNOWN",
)
internal data class WorkOrderAttachmentCatalogItem(
    val id: Long, val kind: String, val fileName: String?, val sha256: String?, val contentType: String?,
    val originalSize: Long?, val sentAt: Instant?, val originalAvailable: Boolean, val previewAvailable: Boolean,
    val thumbnailAvailable: Boolean, val availability: String, val sourceQuality: String, val pageCount: Int?,
)
internal data class WorkOrderAttachmentCatalogPage(val items: List<WorkOrderAttachmentCatalogItem>, val hasMore: Boolean)
internal data class WechatMessageRecord(
    val id: Long, val businessType: String, val rawContent: String, val matchedSnippet: String, val sentAt: Instant,
    val sourceKey: String, val sourceName: String, val senderUsername: String?, val senderDisplay: String?,
    val senderGroupNickname: String?, val displayName: String, val plateNumbers: List<String>,
    val attachments: List<WorkOrderAttachment>, val catalogRevision: Long, val passageSenderAlias: String? = null,
)
internal data class WechatMessagePage(val records: List<WechatMessageRecord>, val nextOffset: Int?)
internal data class WechatMessageChangePage(
    val catalogVersion: Long, val nextVersion: Long, val nextId: Long, val hasMore: Boolean,
    val records: List<WechatMessageRecord>, val tombstones: List<CatalogTombstone>, val fullSyncRequired: Boolean,
)
internal data class WechatMessageFullCatalogPage(val catalogVersion: Long, val records: List<WechatMessageRecord>, val hasMore: Boolean)
@kotlinx.serialization.Serializable
internal data class WechatPassageSenderCandidate(val senderUsername: String, val displayName: String)
@kotlinx.serialization.Serializable
internal data class WechatPassageSenderCandidates(val items: List<WechatPassageSenderCandidate>, val hasMore: Boolean)
internal data class WechatPassageSender(val senderUsername: String, val originalDisplayName: String?, val displayAlias: String, val enabled: Boolean)
private data class ExistingPassageSender(val displayAlias: String, val enabled: Boolean)
private data class PassageSenderMessage(val id: Long, val rawContent: String)
private data class AttachmentOwners(val recordIds: List<Long>, val messageIds: List<Long>)
internal data class WechatAttachmentAssociationStats(val total: Int, val completed: Int, val pending: Int)
internal data class WechatSyncIntegrity(
    val unconfirmedBatchCount: Int,
    val retryTaskCount: Int,
    val metadataOnlyAttachmentCount: Int,
    val failedTaskCount: Int,
    val status: String,
)
internal data class AttachmentCacheStatusSummary(
    val clientCount: Int,
    val completedCount: Int,
    val completedPdfCount: Int,
    val pendingCount: Int,
    val failedCount: Int,
    val sourceUnavailableCount: Int,
    val totalBytes: Long,
    val currentClient: AttachmentCacheClientStatus?,
    val clients: List<AttachmentCacheClientStatus>,
    val page: Int,
    val pageSize: Int,
    val totalItems: Int,
    val totalPages: Int,
)
internal data class AttachmentCacheClientStatus(
    val userId: Long,
    val username: String,
    val clientInstanceId: String,
    val completedCount: Int,
    val completedPdfCount: Int,
    val pendingCount: Int,
    val failedCount: Int,
    val sourceUnavailableCount: Int,
    val totalBytes: Long,
    val updatedAt: Instant,
    val current: Boolean,
)
private data class CacheStatusTotals(
    val clientCount: Int,
    val completedCount: Int,
    val completedPdfCount: Int,
    val pendingCount: Int,
    val failedCount: Int,
    val sourceUnavailableCount: Int,
    val totalBytes: Long,
)

internal data class AttachmentCachePage(val page: Int, val totalPages: Int)

internal fun resolveAttachmentCachePage(totalItems: Int, requestedPage: Int, pageSize: Int): AttachmentCachePage {
    require(totalItems >= 0) { "客户端数量不能为负数" }
    require(pageSize in setOf(5, 10, 20)) { "每页设备数量无效" }
    val totalPages = if (totalItems == 0) 0 else (totalItems + pageSize - 1) / pageSize
    return AttachmentCachePage(
        page = if (totalPages == 0) 1 else requestedPage.coerceIn(1, totalPages),
        totalPages = totalPages,
    )
}

internal fun isSuccessfulWechatSyncHeartbeat(status: String, backlogCount: Int, errorCode: String?): Boolean =
    status == "HEALTHY" && backlogCount == 0 && errorCode == null

internal fun beijingOrderYear(sentAt: Instant): Int = sentAt.atZone(ZoneId.of("Asia/Shanghai")).year

internal data class WechatSyncIssue(
    val type: String, val recordId: Long?, val imageId: Long?, val sourceName: String, val sentAt: Instant, val summary: String,
    val attachmentKind: String? = null, val fileName: String? = null, val pageCount: Int? = null,
    val sha256: String? = null, val sourceQuality: String = "UNKNOWN", val availability: String = "UNKNOWN",
    val candidates: List<WechatAttachmentCandidate> = emptyList(),
)
internal data class WechatAttachmentCandidate(val recordId: Long, val orderNumber: String?, val sentAt: Instant, val summary: String)
internal data class WorkOrderCorrection(
    val orderNumber: String?, val rawPlate: String?, val vehicleType: String?, val declaredPeople: Int?, val rawValidTime: String?,
    val location: String?, val verificationMethod: String?, val reason: String?, val remarks: String?, val status: String,
)
internal data class WechatSourceStatus(val sourceKey: String, val displayName: String, val status: String, val latestMessageAt: Instant?, val lastHeartbeatAt: Instant?, val lastUploadedAt: Instant?, val backlogCount: Int, val errorCode: String?)
internal data class WorkOrderImageUpload(
    val sourceKey: String, val sourceName: String, val localAttachmentId: String, val localMessageId: String?, val senderUsername: String?, val senderDisplay: String?,
    val sentAt: Instant, val sha256: String?, val originalContentType: String?, val originalSize: Long?, val originalPath: String?,
    val previewPath: String?, val previewSize: Long?, val thumbnailPath: String?, val thumbnailSize: Long?, val availability: String,
    val attachmentKind: String = "IMAGE", val fileName: String? = null, val pageCount: Int? = null,
    val sourceQuality: String = "UNKNOWN",
)
internal data class StoredImageVariant(val relativePath: String, val contentType: String, val size: Long, val sha256: String?)
internal class WorkOrderPermissionException : RuntimeException("当前账号没有微信车单访问权限")
internal class WorkOrderNotFoundException : RuntimeException("微信车单不存在")
internal class WorkOrderCatalogVersionConflictException : RuntimeException("微信目录已更新，请重新同步")

internal fun shouldReplaceAttachmentQuality(current: String, incoming: String): Boolean =
    attachmentQualityRank(incoming) >= attachmentQualityRank(current)

private fun attachmentQualityRank(value: String): Int = when (value) {
    "ORIGINAL" -> 3
    "HIGH_DEFINITION" -> 2
    "THUMBNAIL" -> 1
    else -> 0
}


internal fun resolveWechatSenderDisplayName(vararg candidates: String?): String =
    candidates.firstOrNull { !it.isNullOrBlank() }?.trim() ?: "未知发送者"
