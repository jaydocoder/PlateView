package com.jaydocoder.plateview.data.workorder

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.Index
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
internal const val ORDER_GEN = "COALESCE((SELECT orderGeneration FROM work_order_catalog_state WHERE userId = :userId), 0)"
internal const val MESSAGE_GEN = "COALESCE((SELECT messageGeneration FROM work_order_catalog_state WHERE userId = :userId), 0)"

@Entity(
    tableName = "work_order_cache",
    primaryKeys = ["userId", "generation", "recordId"],
    indices = [
        Index(value = ["userId", "sentAt", "recordId"]),
        Index(value = ["userId", "sourceKey", "orderYear", "orderNumber", "sentAt", "recordId"]),
        Index(value = ["userId", "normalizedPlate"]),
        Index(value = ["userId", "orderNumber"]),
        Index(value = ["userId", "isLatest", "sentAt", "recordId"]),
        Index(value = ["userId", "latestGroupKey", "sentAt", "recordId"]),
    ],
)
data class WorkOrderCacheEntity(
    val userId: Long,
    val recordId: Long,
    val orderNumber: String?,
    val rawPlate: String?,
    val status: String,
    val sourceName: String,
    val location: String?,
    val rawValidTime: String?,
    val sentAt: String,
    val searchableText: String,
    val catalogRevision: Long,
    val cachedAt: Long,
    val lastValidatedAt: Long,
    val detailJson: String,
    val orderYear: Int = 0,
    val sourceKey: String = "",
    val normalizedPlate: String? = null,
    val rawContent: String = "",
    val remarks: String? = null,
    val senderUsername: String? = null,
    val senderDisplay: String? = null,
    val senderGroupNickname: String? = null,
    val displayName: String? = null,
    val isLatest: Boolean = true,
    val latestGroupKey: String = "",
    val displaySummary: String = "",
    @androidx.room.ColumnInfo(defaultValue = "0") val generation: Long = 0,
    val passageSenderAlias: String? = null,
)

@Entity(tableName = "work_order_catalog_state")
data class WorkOrderCatalogStateEntity(
    @PrimaryKey val userId: Long,
    val catalogVersion: Long,
    val messageCatalogVersion: Long,
    val checkedAtEpochMillis: Long,
    @androidx.room.ColumnInfo(defaultValue = "0") val orderGeneration: Long = 0,
    @androidx.room.ColumnInfo(defaultValue = "0") val messageGeneration: Long = 0,
    @androidx.room.ColumnInfo(defaultValue = "0") val orderNeedsRebuild: Boolean = false,
    @androidx.room.ColumnInfo(defaultValue = "0") val messageNeedsRebuild: Boolean = false,
)

@Entity(
    tableName = "wechat_message_cache",
    primaryKeys = ["userId", "generation", "messageId"],
    indices = [
        Index(value = ["userId", "sentAt", "messageId"]),
        Index(value = ["userId", "sourceKey", "sentAt", "messageId"]),
    ],
)
data class WechatMessageCacheEntity(
    val userId: Long,
    val messageId: Long,
    val businessType: String,
    val displayName: String,
    val sourceName: String,
    val sentAt: String,
    val searchableText: String,
    val catalogRevision: Long,
    val cachedAt: Long,
    val lastValidatedAt: Long,
    val detailJson: String,
    val rawContent: String = "",
    val matchedSnippet: String = "",
    val senderUsername: String? = null,
    val senderDisplay: String? = null,
    val senderGroupNickname: String? = null,
    val sourceKey: String = "",
    val plateNumbers: String = "",
    val displaySummary: String = "",
    @androidx.room.ColumnInfo(defaultValue = "0") val generation: Long = 0,
    val passageSenderAlias: String? = null,
)

@Entity(
    tableName = "wechat_attachment_download_tasks",
    primaryKeys = ["userId", "attachmentId", "variant", "sha256", "sourceQuality"],
    indices = [Index(value = ["userId", "status", "nextRetryAt", "foregroundRequested", "priority", "createdAt"])],
)
data class WechatAttachmentDownloadTaskEntity(
    val userId: Long,
    val attachmentId: Long,
    val kind: String,
    val fileName: String?,
    val variant: String,
    val sha256: String,
    val sourceQuality: String,
    val expectedSize: Long?,
    val downloadedBytes: Long,
    val localPath: String?,
    val status: String,
    val priority: Int,
    val foregroundRequested: Boolean,
    val attemptCount: Int,
    val nextRetryAt: Long?,
    val lastErrorCode: String?,
    val manifestRevision: Long,
    val sentAt: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

@Dao
interface WorkOrderCacheDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAttachmentTasks(tasks: List<WechatAttachmentDownloadTaskEntity>)

    @Query("DELETE FROM wechat_attachment_download_tasks WHERE userId = :userId")
    suspend fun clearAttachmentTasks(userId: Long)

    @Query("DELETE FROM wechat_attachment_download_tasks WHERE userId = :userId AND attachmentId = :attachmentId AND variant = :variant AND sha256 = :sha256 AND sourceQuality = :sourceQuality")
    suspend fun deleteAttachmentTask(userId: Long, attachmentId: Long, variant: String, sha256: String, sourceQuality: String)

    @Query("SELECT * FROM wechat_attachment_download_tasks WHERE userId = :userId")
    suspend fun attachmentTasks(userId: Long): List<WechatAttachmentDownloadTaskEntity>

    @Query("SELECT * FROM wechat_attachment_download_tasks WHERE userId = :userId AND status = :status")
    suspend fun attachmentTasksByStatus(userId: Long, status: String): List<WechatAttachmentDownloadTaskEntity>

    @Query("SELECT * FROM wechat_attachment_download_tasks WHERE userId = :userId AND attachmentId = :attachmentId AND status <> 'REVOKED' ORDER BY updatedAt DESC, priority DESC LIMIT 1")
    fun observeAttachmentTask(userId: Long, attachmentId: Long): Flow<WechatAttachmentDownloadTaskEntity?>

    @Query("SELECT * FROM wechat_attachment_download_tasks WHERE userId = :userId AND attachmentId = :attachmentId AND variant = :variant AND sha256 = :sha256 AND sourceQuality = :sourceQuality LIMIT 1")
    suspend fun attachmentTask(userId: Long, attachmentId: Long, variant: String, sha256: String, sourceQuality: String): WechatAttachmentDownloadTaskEntity?

    @Query(
        "SELECT * FROM wechat_attachment_download_tasks WHERE userId = :userId AND status IN ('DISCOVERED', 'WAITING_NETWORK', 'RETRY_WAIT') AND (nextRetryAt IS NULL OR nextRetryAt <= :now) ORDER BY foregroundRequested DESC, priority DESC, createdAt DESC LIMIT :limit",
    )
    suspend fun readyAttachmentTasks(userId: Long, now: Long, limit: Int): List<WechatAttachmentDownloadTaskEntity>

    @Query("UPDATE wechat_attachment_download_tasks SET status = :status, downloadedBytes = :downloadedBytes, localPath = :localPath, attemptCount = :attemptCount, nextRetryAt = :nextRetryAt, lastErrorCode = :lastErrorCode, foregroundRequested = :foregroundRequested, updatedAt = :updatedAt WHERE userId = :userId AND attachmentId = :attachmentId AND variant = :variant AND sha256 = :sha256 AND sourceQuality = :sourceQuality")
    suspend fun updateAttachmentTask(
        userId: Long,
        attachmentId: Long,
        variant: String,
        sha256: String,
        sourceQuality: String,
        status: String,
        downloadedBytes: Long,
        localPath: String?,
        attemptCount: Int,
        nextRetryAt: Long?,
        lastErrorCode: String?,
        foregroundRequested: Boolean,
        updatedAt: Long,
    )

    @Query("UPDATE wechat_attachment_download_tasks SET priority = :priority, foregroundRequested = 1, status = CASE WHEN status = 'FAILED' THEN 'DISCOVERED' ELSE status END, attemptCount = CASE WHEN status = 'FAILED' THEN 0 ELSE attemptCount END, nextRetryAt = NULL, updatedAt = :updatedAt WHERE userId = :userId AND attachmentId = :attachmentId AND status <> 'REVOKED'")
    suspend fun prioritizeAttachment(userId: Long, attachmentId: Long, priority: Int, updatedAt: Long)

    @Query("UPDATE wechat_attachment_download_tasks SET status = 'REVOKED', foregroundRequested = 0, updatedAt = :updatedAt WHERE userId = :userId AND manifestRevision <> :manifestRevision AND status <> 'REVOKED'")
    suspend fun revokeMissingAttachmentTasks(userId: Long, manifestRevision: Long, updatedAt: Long)
    @Query(
        """
        SELECT c.* FROM work_order_cache AS c
        WHERE c.userId = :userId AND c.searchableText LIKE '%' || :keyword || '%'
          AND c.generation = $ORDER_GEN
          AND (
            c.isLatest = 1 OR c.orderNumber IS NULL OR NOT EXISTS (
                SELECT 1 FROM work_order_cache AS n
                WHERE n.userId = c.userId
                  AND n.generation = c.generation
                  AND n.sourceKey = c.sourceKey
                  AND n.orderYear = c.orderYear
                  AND n.orderNumber = c.orderNumber
                  AND (n.sentAt > c.sentAt OR (n.sentAt = c.sentAt AND n.recordId > c.recordId))
            )
          )
        ORDER BY
          CASE WHEN c.orderYear = CAST(strftime('%Y', 'now', '+8 hours') AS INTEGER) THEN 0 ELSE 1 END,
          c.orderYear DESC,
          CASE WHEN LENGTH(c.orderNumber) = 7
                     AND c.orderNumber NOT GLOB '*[^0-9]*'
                     AND CAST(SUBSTR(c.orderNumber, 1, 2) AS INTEGER) BETWEEN 1 AND 12
                     AND CAST(SUBSTR(c.orderNumber, 3, 2) AS INTEGER) BETWEEN 1 AND 31
               THEN 0 ELSE 1 END,
          CASE WHEN LENGTH(c.orderNumber) = 7
                     AND c.orderNumber NOT GLOB '*[^0-9]*'
                     AND CAST(SUBSTR(c.orderNumber, 1, 2) AS INTEGER) BETWEEN 1 AND 12
                     AND CAST(SUBSTR(c.orderNumber, 3, 2) AS INTEGER) BETWEEN 1 AND 31
               THEN CAST(c.orderNumber AS INTEGER) END DESC,
          c.sentAt DESC,
          c.recordId DESC
        LIMIT :limit
        """,
    )
    suspend fun search(userId: Long, keyword: String, limit: Int): List<WorkOrderCacheEntity>

    @Query("SELECT * FROM work_order_cache WHERE userId = :userId AND generation = $ORDER_GEN AND recordId = :recordId")
    suspend fun get(userId: Long, recordId: Long): WorkOrderCacheEntity?

    @Query("SELECT * FROM wechat_message_cache WHERE userId = :userId AND generation = $MESSAGE_GEN AND searchableText LIKE '%' || :keyword || '%' ORDER BY sentAt DESC, messageId DESC LIMIT :limit")
    suspend fun searchMessages(userId: Long, keyword: String, limit: Int): List<WechatMessageCacheEntity>

    @Query("SELECT * FROM wechat_message_cache WHERE userId = :userId AND generation = $MESSAGE_GEN AND messageId = :messageId")
    suspend fun getMessage(userId: Long, messageId: Long): WechatMessageCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(records: List<WechatMessageCacheEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(records: List<WorkOrderCacheEntity>)

    @Query("DELETE FROM work_order_cache WHERE userId = :userId AND recordId IN (:recordIds)")
    suspend fun deleteRecords(userId: Long, recordIds: List<Long>)

    @Query("DELETE FROM wechat_message_cache WHERE userId = :userId AND messageId IN (:messageIds)")
    suspend fun deleteMessages(userId: Long, messageIds: List<Long>)

    @Query("SELECT * FROM work_order_catalog_state WHERE userId = :userId")
    suspend fun state(userId: Long): WorkOrderCatalogStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun updateState(state: WorkOrderCatalogStateEntity)

    @Transaction
    suspend fun applyCatalogSync(
        records: List<WorkOrderCacheEntity>,
        messages: List<WechatMessageCacheEntity>,
        removedRecordIds: List<Long>,
        removedMessageIds: List<Long>,
        replaceWorkOrders: Boolean,
        replaceMessages: Boolean,
        state: WorkOrderCatalogStateEntity,
    ) {
        if (replaceWorkOrders) clearRecords(state.userId)
        if (replaceMessages) clearMessages(state.userId)
        if (records.isNotEmpty()) upsert(records)
        if (messages.isNotEmpty()) upsertMessages(messages)
        if (removedRecordIds.isNotEmpty()) deleteRecords(state.userId, removedRecordIds)
        if (removedMessageIds.isNotEmpty()) deleteMessages(state.userId, removedMessageIds)
        updateState(state)
    }

    @Query("INSERT INTO work_order_cache(userId,recordId,orderNumber,rawPlate,status,sourceName,location,rawValidTime,sentAt,searchableText,catalogRevision,cachedAt,lastValidatedAt,detailJson,orderYear,sourceKey,normalizedPlate,rawContent,remarks,senderUsername,senderDisplay,senderGroupNickname,displayName,isLatest,latestGroupKey,displaySummary,generation,passageSenderAlias) SELECT userId,recordId,orderNumber,rawPlate,status,sourceName,location,rawValidTime,sentAt,searchableText,catalogRevision,cachedAt,lastValidatedAt,detailJson,orderYear,sourceKey,normalizedPlate,rawContent,remarks,senderUsername,senderDisplay,senderGroupNickname,displayName,isLatest,latestGroupKey,displaySummary,:staging,passageSenderAlias FROM work_order_cache WHERE userId=:userId AND generation=:active")
    suspend fun cloneOrders(userId: Long, active: Long, staging: Long)

    @Query("INSERT INTO wechat_message_cache(userId,messageId,businessType,displayName,sourceName,sentAt,searchableText,catalogRevision,cachedAt,lastValidatedAt,detailJson,rawContent,matchedSnippet,senderUsername,senderDisplay,senderGroupNickname,sourceKey,plateNumbers,displaySummary,generation,passageSenderAlias) SELECT userId,messageId,businessType,displayName,sourceName,sentAt,searchableText,catalogRevision,cachedAt,lastValidatedAt,detailJson,rawContent,matchedSnippet,senderUsername,senderDisplay,senderGroupNickname,sourceKey,plateNumbers,displaySummary,:staging,passageSenderAlias FROM wechat_message_cache WHERE userId=:userId AND generation=:active")
    suspend fun cloneMessages(userId: Long, active: Long, staging: Long)

    @Query("DELETE FROM work_order_cache WHERE userId=:userId AND generation=:gen AND recordId IN (:ids)")
    suspend fun removeOrders(userId: Long, gen: Long, ids: List<Long>)

    @Query("DELETE FROM wechat_message_cache WHERE userId=:userId AND generation=:gen AND messageId IN (:ids)")
    suspend fun removeMessages(userId: Long, gen: Long, ids: List<Long>)

    @Transaction
    suspend fun orderPage(userId: Long, gen: Long, rows: List<WorkOrderCacheEntity>, ids: List<Long>, publish: WorkOrderCatalogStateEntity?) {
        if (rows.isNotEmpty()) upsert(rows)
        if (ids.isNotEmpty()) removeOrders(userId, gen, ids)
        if (publish != null) updateState(publish)
    }

    @Transaction
    suspend fun messagePage(userId: Long, gen: Long, rows: List<WechatMessageCacheEntity>, ids: List<Long>, publish: WorkOrderCatalogStateEntity?) {
        if (rows.isNotEmpty()) upsertMessages(rows)
        if (ids.isNotEmpty()) removeMessages(userId, gen, ids)
        if (publish != null) updateState(publish)
    }

    @Query("DELETE FROM work_order_cache WHERE userId = :userId AND generation != :active")
    suspend fun discardOtherOrders(userId: Long, active: Long)

    @Query("DELETE FROM wechat_message_cache WHERE userId = :userId AND generation != :active")
    suspend fun discardOtherMessages(userId: Long, active: Long)

    @Query("DELETE FROM work_order_cache WHERE userId = :userId")
    suspend fun clearRecords(userId: Long)

    @Query("DELETE FROM work_order_catalog_state WHERE userId = :userId")
    suspend fun clearState(userId: Long)

    @Query("DELETE FROM wechat_message_cache WHERE userId = :userId")
    suspend fun clearMessages(userId: Long)

    @Transaction
    suspend fun revokeWorkOrders(userId: Long) {
        clearRecords(userId)
        val current = state(userId) ?: WorkOrderCatalogStateEntity(userId, 0, 0, 0)
        updateState(current.copy(catalogVersion = 0, checkedAtEpochMillis = 0, orderNeedsRebuild = false))
    }

    @Transaction
    suspend fun revokeMessages(userId: Long) {
        clearMessages(userId)
        val current = state(userId) ?: WorkOrderCatalogStateEntity(userId, 0, 0, 0)
        updateState(current.copy(messageCatalogVersion = 0, checkedAtEpochMillis = 0, messageNeedsRebuild = false))
    }

    @Query("DELETE FROM work_order_cache")
    suspend fun clearAllRecords()

    @Query("DELETE FROM work_order_catalog_state")
    suspend fun clearAllStates()

    @Query("DELETE FROM wechat_message_cache")
    suspend fun clearAllMessages()

    @Query("DELETE FROM wechat_attachment_download_tasks")
    suspend fun clearAllAttachmentTasks()

    @Transaction
    suspend fun clear(userId: Long) { clearRecords(userId); clearState(userId); clearMessages(userId); clearAttachmentTasks(userId) }

    @Transaction
    suspend fun clearAll() { clearAllRecords(); clearAllStates(); clearAllMessages(); clearAllAttachmentTasks() }
}

@Database(entities = [WorkOrderCacheEntity::class, WorkOrderCatalogStateEntity::class, WechatMessageCacheEntity::class, WechatAttachmentDownloadTaskEntity::class], version = 13, exportSchema = true)
abstract class WorkOrderCacheDatabase : RoomDatabase() {
    abstract fun dao(): WorkOrderCacheDao
}
