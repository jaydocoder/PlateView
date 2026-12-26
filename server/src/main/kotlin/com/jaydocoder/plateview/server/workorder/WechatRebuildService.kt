package com.jaydocoder.plateview.server.workorder

import com.jaydocoder.plateview.server.infrastructure.database.JooqConfiguration
import com.jaydocoder.plateview.server.jooq.tables.ClientCatalogState.CLIENT_CATALOG_STATE
import com.jaydocoder.plateview.server.jooq.tables.WechatRebuildRuns.WECHAT_REBUILD_RUNS
import com.jaydocoder.plateview.server.jooq.tables.WechatSources.WECHAT_SOURCES
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderAttachmentManifestState.WORK_ORDER_ATTACHMENT_MANIFEST_STATE
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderCatalogState.WORK_ORDER_CATALOG_STATE
import com.jaydocoder.plateview.server.jooq.tables.WorkOrderImages.WORK_ORDER_IMAGES
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Connection
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.jooq.impl.DSL

internal class WechatRebuildLockedException(message: String) : IllegalStateException(message)

internal class WechatRebuildService(private val dataSource: DataSource) {
    fun listBackups(): List<WechatBackupResponse> {
        val root = File(System.getenv("PLATEVIEW_BACKUP_DIR") ?: "./backups").canonicalFile
        return root.listFiles { file -> file.isFile && file.extension == "dump" }
            ?.sortedByDescending { it.lastModified() }
            ?.take(3)
            ?.map { file ->
                val digest = MessageDigest.getInstance("SHA-256").digest(file.inputStream().use { it.readBytes() })
                    .joinToString("") { "%02x".format(it) }
                WechatBackupResponse(
                    id = file.name,
                    createdAt = Instant.ofEpochMilli(file.lastModified()).toString(),
                    sizeBytes = file.length(),
                    sha256 = digest,
                    verified = runCatching {
                        val sidecar = File("${file.absolutePath}.sha256")
                        val sidecarMatches = sidecar.takeIf { it.isFile }?.readText()?.trim()?.split(Regex("\\s+"))?.firstOrNull()
                            ?.equals(digest, ignoreCase = true) == true
                        sidecarMatches || (ProcessBuilder("pg_restore", "--list", file.absolutePath).redirectErrorStream(true).start().waitFor() == 0)
                    }.getOrDefault(false),
                )
            }
            ?: emptyList()
    }

    fun requestBackupRestore(actorId: Long, backupId: String): WechatBackupRestoreResponse {
        val root = File(System.getenv("PLATEVIEW_BACKUP_DIR") ?: "./backups").canonicalFile
        require(backupId.matches(Regex("[A-Za-z0-9._-]+\\.dump"))) { "备份标识无效" }
        val file = File(root, backupId).canonicalFile
        require(file.parentFile == root && file.isFile) { "备份文件不存在或不在允许目录" }
        val backup = listBackups().firstOrNull { it.id == backupId } ?: throw IllegalArgumentException("只允许恢复最近三个备份")
        require(backup.verified) { "备份尚未通过归档校验" }
        expireStaleRuns()
        val active = current()
        require(active == null) { "当前存在微信重构批次，请先完成或取消后再恢复" }
        val runId = UUID.randomUUID()
        transaction { connection ->
            dsl(connection).insertInto(WECHAT_REBUILD_RUNS)
                .set(DSL.field("run_id", UUID::class.java), runId)
                .set(DSL.field("actor_id", Long::class.java), actorId)
                .set(DSL.field("status", String::class.java), "LOCKED")
                .set(DSL.field("expires_at", java.sql.Timestamp::class.java), java.sql.Timestamp.from(Instant.now().plusSeconds(3600)))
                .set(DSL.field("backup_path", String::class.java), file.absolutePath)
                .set(DSL.field("backup_sha256", String::class.java), backup.sha256)
                .set(jsonbField("preview_report"), jsonb("{\"restore\":1}"))
                .execute()
        }
        val script = System.getenv("PLATEVIEW_RESTORE_SCRIPT")?.trim().orEmpty()
        if (script.isBlank()) {
            transaction { connection ->
                dsl(connection).update(WECHAT_REBUILD_RUNS)
                    .set(DSL.field("status", String::class.java), "FAILED")
                    .set(DSL.field("last_error", String::class.java), "服务端未配置数据库恢复脚本")
                    .where(DSL.field("run_id").eq(runId))
                    .execute()
            }
            throw IllegalArgumentException("服务端未配置数据库恢复脚本，已拒绝执行恢复")
        }
        return try {
            val process = ProcessBuilder(script, file.absolutePath, backup.sha256).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            require(exitCode == 0) { "数据库恢复脚本失败：${output.take(500)}" }
            transaction { connection ->
                dsl(connection).update(WECHAT_REBUILD_RUNS)
                    .set(DSL.field("status", String::class.java), "COMPLETED")
                    .set(DSL.field("completed_at", java.sql.Timestamp::class.java), java.sql.Timestamp.from(Instant.now()))
                    .setNull(DSL.field("last_error", String::class.java))
                    .where(DSL.field("status").`in`("BACKUP_VERIFYING", "LOCKED", "CLEANING", "REBUILDING", "VERIFYING"))
                    .execute()
            }
            WechatBackupRestoreResponse(backupId, true, "恢复脚本已完成，客户端需要重新确认微信目录")
        } catch (error: Throwable) {
            runCatching {
                transaction { connection ->
                    dsl(connection).update(WECHAT_REBUILD_RUNS)
                        .set(DSL.field("status", String::class.java), "FAILED")
                        .set(DSL.field("last_error", String::class.java), error.message?.take(500))
                        .where(DSL.field("run_id").eq(runId))
                        .execute()
                }
            }
            throw error
        }
    }

    fun assertUploadAllowed() {
        dataSource.connection.use { connection ->
            val active = activeRun(connection)
            active?.let { (runId, status) ->
                throw WechatRebuildLockedException("微信数据正在重建（批次$runId，状态$status），暂时拒绝上传")
            }
        }
    }

    fun preview(actorId: Long, expiresAt: Instant): WechatRebuildRunResponse = transaction { connection ->
        expireStaleRuns(connection)
        val active = activeRunId(connection)
        if (active != null) return@transaction readRun(connection, active)!!
        val runId = UUID.randomUUID()
        val report = connection.countPreview()
        dsl(connection).insertInto(WECHAT_REBUILD_RUNS)
            .set(DSL.field("run_id", UUID::class.java), runId)
            .set(DSL.field("actor_id", Long::class.java), actorId)
            .set(DSL.field("expires_at", java.sql.Timestamp::class.java), java.sql.Timestamp.from(expiresAt))
            .set(jsonbField("preview_report"), jsonb(report.toString()))
            .execute()
        readRun(connection, runId)!!
    }

    fun lock(actorId: Long, runId: UUID, confirmation: String): WechatRebuildRunResponse = transaction { connection ->
        require(confirmation == runId.toString()) { "确认标识必须等于重建批次编号" }
        val current = readRunForUpdate(connection, runId) ?: throw IllegalArgumentException("重建批次不存在")
        require(current.actorId == actorId) { "只能操作自己创建的重建批次" }
        require(current.status == "PREVIEW") { "只有预览状态的批次可以加锁" }
        require(OffsetDateTime.parse(current.expiresAt).toInstant().isAfter(Instant.now())) { "重建批次预览已过期" }
        dsl(connection).update(WECHAT_REBUILD_RUNS)
            .set(DSL.field("status", String::class.java), "BACKUP_VERIFYING")
            .set(DSL.field("locked_at", java.sql.Timestamp::class.java), java.sql.Timestamp.from(Instant.now()))
            .where(DSL.field("run_id").eq(runId))
            .execute()
        readRun(connection, runId)!!
    }

    fun backupVerify(actorId: Long, runId: UUID, backupPath: String?, expectedSha256: String?): WechatRebuildRunResponse = transaction { connection ->
        val current = readRunForUpdate(connection, runId) ?: throw IllegalArgumentException("重建批次不存在")
        require(current.actorId == actorId) { "只能操作自己创建的重建批次" }
        require(current.status == "PREVIEW" || current.status == "BACKUP_VERIFYING") { "当前批次不在备份验证阶段" }
        val configured = backupPath?.trim().orEmpty()
        val automatic = System.getenv("WECHAT_REBUILD_BACKUP_PATH")?.trim().orEmpty()
        val backupDirectory = File(System.getenv("PLATEVIEW_BACKUP_DIR") ?: "./backups").canonicalFile
        val latest = backupDirectory.listFiles { file -> file.isFile && (file.extension == "dump" || file.name.endsWith(".sql")) }
            ?.maxByOrNull { it.lastModified() }?.absolutePath.orEmpty()
        var file = File(configured.ifBlank { automatic.ifBlank { latest } }).canonicalFile
        if (!file.isFile && configured.isBlank() && automatic.isBlank() &&
            System.getenv("WECHAT_REBUILD_AUTO_BACKUP")?.lowercase() != "false"
        ) {
            file = createAutomaticBackup(backupDirectory)
        }
        require(file.isFile) { "备份文件不存在，且首次自动备份未生成" }
        val digest = MessageDigest.getInstance("SHA-256").digest(file.inputStream().use { it.readBytes() }).joinToString("") { "%02x".format(it) }
        require(expectedSha256.isNullOrBlank() || expectedSha256.equals(digest, ignoreCase = true)) { "备份校验值不匹配" }
        dsl(connection).update(WECHAT_REBUILD_RUNS)
            .set(DSL.field("status", String::class.java), "LOCKED")
            .set(DSL.field("backup_path", String::class.java), file.absolutePath)
            .set(DSL.field("backup_sha256", String::class.java), digest)
            .set(DSL.field("locked_at", java.sql.Timestamp::class.java), java.sql.Timestamp.from(Instant.now()))
            .where(DSL.field("run_id").eq(runId))
            .execute()
        readRun(connection, runId)!!
    }

    private fun createAutomaticBackup(directory: File): File {
        directory.mkdirs()
        val store = Files.getFileStore(directory.toPath())
        val usedPercent = ((store.totalSpace - store.usableSpace) * 100L) / store.totalSpace.coerceAtLeast(1L)
        val maxUsage = System.getenv("WECHAT_REBUILD_MAX_DISK_USAGE_PERCENT")?.toLongOrNull() ?: 85L
        require(usedPercent < maxUsage) { "备份目录磁盘使用率已达到${usedPercent}%，超过${maxUsage}%阈值，已停止自动备份" }
        val file = File(directory, "plateview-rebuild-${java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now())}.dump")
        val databaseUrl = System.getenv("DATABASE_URL").orEmpty()
        val match = Regex("jdbc:postgresql://([^:/]+)(?::(\\d+))?/([^?]+)").matchEntire(databaseUrl)
            ?: throw IllegalStateException("无法从数据库配置解析自动备份地址")
        val host = match.groupValues[1]
        val port = match.groupValues[2].ifBlank { "5432" }
        val database = match.groupValues[3]
        val process = ProcessBuilder("pg_dump", "-Fc", "-h", host, "-p", port, "-U", System.getenv("DATABASE_USERNAME").orEmpty(), "-d", database)
            .redirectOutput(file)
            .redirectErrorStream(false)
            .apply { environment()["PGPASSWORD"] = System.getenv("DATABASE_PASSWORD").orEmpty() }
            .start()
        val error = process.errorStream.bufferedReader().use { it.readText() }
        require(process.waitFor() == 0 && file.isFile && file.length() > 0) { "首次自动备份失败：${error.take(300)}" }
        val digest = MessageDigest.getInstance("SHA-256").digest(file.inputStream().use { it.readBytes() }).joinToString("") { "%02x".format(it) }
        File("${file.absolutePath}.sha256").writeText("$digest  ${file.name}\n")
        val verify = ProcessBuilder("pg_restore", "--list", file.absolutePath).redirectErrorStream(true).start()
        require(verify.waitFor() == 0) { "首次自动备份归档校验失败" }
        return file
    }

    fun clean(actorId: Long, runId: UUID, confirmation: String): WechatRebuildRunResponse = transaction { connection ->
        require(confirmation == runId.toString()) { "确认标识必须等于重建批次编号" }
        val current = readRunForUpdate(connection, runId) ?: throw IllegalArgumentException("重建批次不存在")
        require(current.actorId == actorId) { "只能操作自己创建的重建批次" }
        if (current.status == "REBUILDING" || current.status == "VERIFYING" || current.status == "COMPLETED") {
            return@transaction current
        }
        require(current.status == "LOCKED") { "重建批次必须先完成备份验证" }
        require(!current.backupSha256.isNullOrBlank()) { "必须先完成备份验证" }
        require(OffsetDateTime.parse(current.expiresAt).toInstant().isAfter(Instant.now())) { "重建维护锁已过期" }
        dsl(connection).update(WECHAT_REBUILD_RUNS)
            .set(DSL.field("status", String::class.java), "CLEANING")
            .where(DSL.field("run_id").eq(runId))
            .execute()
        val fileReport = connection.attachmentFileReport()
        val deleted = connection.cleanWechatData()
        dsl(connection).update(WECHAT_REBUILD_RUNS)
            .set(DSL.field("status", String::class.java), "REBUILDING")
            .set(jsonbField("deleted_counts"), jsonb(deleted.toString()))
            .set(jsonbField("file_report"), jsonb(fileReport.toString()))
            .where(DSL.field("run_id").eq(runId))
            .execute()
        readRun(connection, runId)!!
    }

    fun cleanupAttachmentFiles(actorId: Long, runId: UUID): WechatRebuildRunResponse = transaction { connection ->
        val current = readRunForUpdate(connection, runId) ?: throw IllegalArgumentException("重建批次不存在")
        require(current.actorId == actorId) { "只能操作自己创建的重建批次" }
        require(current.status == "REBUILDING" || current.status == "FAILED") { "当前批次不在附件清理阶段" }
        val paths = current.fileReport["paths"]?.jsonArray?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
        val root = File(System.getenv("WORK_ORDER_IMAGE_DIR") ?: "./data/work-order-images").canonicalFile
        var deleted = 0
        var missing = 0
        var rejected = 0
        val remaining = mutableListOf<JsonPrimitive>()
        paths.forEach { raw ->
            val file = runCatching {
                val candidate = File(raw)
                if (candidate.isAbsolute) candidate.canonicalFile else File(root, raw).canonicalFile
            }.getOrNull()
            if (file == null || !file.path.startsWith(root.path + File.separator)) { rejected++; remaining += JsonPrimitive(raw); return@forEach }
            if (!file.exists()) { missing++; return@forEach }
            if (file.delete()) deleted++ else { rejected++; remaining += JsonPrimitive(raw) }
        }
        val report = buildJsonObject {
            put("paths", JsonArray(remaining))
            put("listed", JsonPrimitive(paths.size))
            put("deleted", JsonPrimitive(deleted))
            put("missing", JsonPrimitive(missing))
            put("rejected", JsonPrimitive(rejected))
        }
        dsl(connection).update(WECHAT_REBUILD_RUNS)
            .set(jsonbField("file_report"), jsonb(report.toString()))
            .set(DSL.field("status", String::class.java), if (rejected == 0) "REBUILDING" else "FAILED")
            .where(DSL.field("run_id").eq(runId))
            .execute()
        readRun(connection, runId)!!
    }

    fun verify(actorId: Long, runId: UUID): WechatRebuildRunResponse = transaction { connection ->
        val current = readRunForUpdate(connection, runId) ?: throw IllegalArgumentException("重建批次不存在")
        require(current.actorId == actorId) { "只能操作自己创建的重建批次" }
        val retryableFalsePositive = current.status == "FAILED" && current.lastError == "微信业务表仍有残留数据"
        require(current.status == "REBUILDING" || current.status == "VERIFYING" || retryableFalsePositive) { "当前批次不在重建阶段" }
        dsl(connection).update(WECHAT_REBUILD_RUNS)
            .set(DSL.field("status", String::class.java), "VERIFYING")
            .setNull(DSL.field("last_error", String::class.java))
            .where(DSL.field("run_id").eq(runId))
            .execute()
        readRun(connection, runId)!!
    }

    fun unlock(actorId: Long, runId: UUID, success: Boolean): WechatRebuildRunResponse = transaction { connection ->
        val current = readRunForUpdate(connection, runId) ?: throw IllegalArgumentException("重建批次不存在")
        require(current.actorId == actorId) { "只能操作自己创建的重建批次" }
        require(current.status != "COMPLETED" && current.status != "CANCELLED") { "重建批次已经结束" }
        dsl(connection).update(WECHAT_REBUILD_RUNS)
            .set(DSL.field("status", String::class.java), if (success) "COMPLETED" else "CANCELLED")
            .set(DSL.field("completed_at", java.sql.Timestamp::class.java), java.sql.Timestamp.from(Instant.now()))
            .where(DSL.field("run_id").eq(runId))
            .execute()
        readRun(connection, runId)!!
    }

    fun current(): WechatRebuildRunResponse? = dataSource.connection.use { connection ->
        val runId = activeRunId(connection) ?: return@use null
        readRun(connection, runId)
    }

    fun collectorStatus(): WechatCollectorRebuildStatus = dataSource.connection.use { connection ->
        val dsl = dsl(connection)
        val generation = dsl.select(DSL.field("rebuild_generation", Long::class.java))
            .from(CLIENT_CATALOG_STATE)
            .where(DSL.field("id").eq(1))
            .fetchOne(0, Long::class.java) ?: 0L
        val active = dsl.select(DSL.field("status", String::class.java))
            .from(WECHAT_REBUILD_RUNS)
            .where(DSL.field("status").`in`(*ACTIVE_STATUSES))
            .and(DSL.field("expires_at").gt(DSL.field("CURRENT_TIMESTAMP")))
            .orderBy(DSL.field("created_at").desc())
            .limit(1)
            .fetchOne(0, String::class.java)
        WechatCollectorRebuildStatus(generation, active)
    }

    private fun activeRun(connection: Connection): Pair<String, String>? = dsl(connection)
        .select(DSL.field("run_id", String::class.java), DSL.field("status", String::class.java))
        .from(WECHAT_REBUILD_RUNS)
        .where(DSL.field("status").`in`(*ACTIVE_STATUSES))
        .and(DSL.field("expires_at").gt(DSL.field("CURRENT_TIMESTAMP")))
        .limit(1)
        .fetchOne()
        ?.let { it.get(0, String::class.java) to it.get(1, String::class.java) }

    private fun activeRunId(connection: Connection): UUID? = dsl(connection)
        .select(DSL.field("run_id", UUID::class.java))
        .from(WECHAT_REBUILD_RUNS)
        .where(DSL.field("status").`in`(*ACTIVE_STATUSES))
        .and(DSL.field("expires_at").gt(DSL.field("CURRENT_TIMESTAMP")))
        .orderBy(DSL.field("created_at").desc())
        .limit(1)
        .fetchOne(0, UUID::class.java)

    private fun jsonbField(name: String) = DSL.field(name, org.jooq.JSONB::class.java)
    private fun jsonb(value: String) = org.jooq.JSONB.valueOf(value)

    private fun Connection.countPreview(): JsonObject = buildJsonObject {
        COUNT_TABLES.forEach { table ->
            val count = dsl(this@countPreview).selectCount().from(DSL.table(table)).fetchOne(0, Long::class.java) ?: 0L
            put(table, JsonPrimitive(count))
        }
    }

    private fun Connection.cleanWechatData(): JsonObject = buildJsonObject {
        // 批量销毁微信业务数据时跳过归并触发器，避免删除命令与替代主记录触发器互相修改同一行。
        val dsl = dsl(this@cleanWechatData)
        dsl.execute(org.jooq.impl.DSL.sql("ALTER TABLE work_order_records DISABLE TRIGGER USER"))
        dsl.execute(org.jooq.impl.DSL.sql("ALTER TABLE wechat_messages DISABLE TRIGGER USER"))
        CLEAN_TABLES.forEach { table ->
            val deleted = dsl.deleteFrom(DSL.table(table)).execute().toLong()
            put(table, JsonPrimitive(deleted))
        }
        dsl.execute(org.jooq.impl.DSL.sql("ALTER TABLE work_order_records ENABLE TRIGGER USER"))
        dsl.execute(org.jooq.impl.DSL.sql("ALTER TABLE wechat_messages ENABLE TRIGGER USER"))
        dsl.update(WECHAT_SOURCES)
            .setNull(DSL.field("latest_message_at", java.sql.Timestamp::class.java))
            .setNull(DSL.field("last_uploaded_at", java.sql.Timestamp::class.java))
            .set(DSL.field("collector_status", String::class.java), "OFFLINE")
            .set(DSL.field("backlog_count", Int::class.java), 0)
            .setNull(DSL.field("error_code", String::class.java))
            .execute()
        dsl.update(WORK_ORDER_CATALOG_STATE)
            .set(DSL.field("revision", Int::class.java), DSL.field("revision", Int::class.java).add(1))
            .where(DSL.field("id").eq(1))
            .execute()
        dsl.update(WORK_ORDER_ATTACHMENT_MANIFEST_STATE)
            .set(DSL.field("revision", Int::class.java), DSL.field("revision", Int::class.java).add(1))
            .where(DSL.field("id").eq(1))
            .execute()
        dsl.update(CLIENT_CATALOG_STATE)
            .set(DSL.field("rebuild_generation", Long::class.java), DSL.field("rebuild_generation", Long::class.java).add(1))
            .where(DSL.field("id").eq(1))
            .execute()
    }

    private fun Connection.attachmentFileReport(): JsonObject = buildJsonObject {
        val paths = mutableListOf<JsonPrimitive>()
        dsl(this@attachmentFileReport).select(
            DSL.field("original_path", String::class.java),
            DSL.field("preview_path", String::class.java),
            DSL.field("thumbnail_path", String::class.java),
        ).from(WORK_ORDER_IMAGES).fetch().forEach { record ->
            listOf(0, 1, 2).mapNotNull { index -> record.get(index, String::class.java) }.forEach { paths += JsonPrimitive(it) }
        }
        put("paths", JsonArray(paths))
        put("listed", JsonPrimitive(paths.size))
    }

    private fun readRun(connection: Connection, runId: UUID): WechatRebuildRunResponse? = dsl(connection)
        .select(
            DSL.field("run_id", UUID::class.java),
            DSL.field("actor_id", Long::class.java),
            DSL.field("status", String::class.java),
            DSL.field("created_at", java.sql.Timestamp::class.java),
            DSL.field("locked_at", java.sql.Timestamp::class.java),
            DSL.field("expires_at", java.sql.Timestamp::class.java),
            DSL.field("completed_at", java.sql.Timestamp::class.java),
            DSL.field("backup_path", String::class.java),
            DSL.field("backup_sha256", String::class.java),
            DSL.field("preview_report::text", String::class.java),
            DSL.field("deleted_counts::text", String::class.java),
            DSL.field("file_report::text", String::class.java),
            DSL.field("last_error", String::class.java),
        )
        .from(WECHAT_REBUILD_RUNS)
        .where(DSL.field("run_id").eq(runId))
        .fetchOne()
        ?.let { record ->
            WechatRebuildRunResponse(
                runId = record.get(0, UUID::class.java).toString(),
                actorId = record.get(1, Long::class.java),
                status = record.get(2, String::class.java),
                createdAt = record.get(3, java.sql.Timestamp::class.java).toInstant().toString(),
                lockedAt = record.get(4, java.sql.Timestamp::class.java)?.toInstant()?.toString(),
                expiresAt = record.get(5, java.sql.Timestamp::class.java).toInstant().toString(),
                completedAt = record.get(6, java.sql.Timestamp::class.java)?.toInstant()?.toString(),
                backupPath = record.get(7, String::class.java),
                backupSha256 = record.get(8, String::class.java),
                previewReport = Json.parseToJsonElement(record.get(9, String::class.java) ?: "{}").jsonObject,
                deletedCounts = Json.parseToJsonElement(record.get(10, String::class.java) ?: "{}").jsonObject,
                fileReport = Json.parseToJsonElement(record.get(11, String::class.java) ?: "{}").jsonObject,
                lastError = record.get(12, String::class.java),
            )
        }

    private fun readRunForUpdate(connection: Connection, runId: UUID): WechatRebuildRunResponse? {
        val found = dsl(connection).selectOne()
            .from(WECHAT_REBUILD_RUNS)
            .where(DSL.field("run_id").eq(runId))
            .forUpdate()
            .fetchOne()
            ?: return null
        return readRun(connection, runId)
    }

    private fun dsl(connection: Connection) = org.jooq.impl.DSL.using(connection, org.jooq.SQLDialect.POSTGRES)

    private fun <T> transaction(block: (Connection) -> T): T = JooqConfiguration.transaction(dataSource, block)

    private fun expireStaleRuns() = transaction { connection -> expireStaleRuns(connection) }

    private fun expireStaleRuns(connection: Connection) {
        dsl(connection).update(WECHAT_REBUILD_RUNS)
            .set(DSL.field("status", String::class.java), "FAILED")
            .set(DSL.field("last_error", String::class.java), "维护批次已过期，已自动释放活动锁")
            .where(DSL.field("status").`in`(*ACTIVE_STATUSES))
            .and(DSL.field("expires_at").le(DSL.field("CURRENT_TIMESTAMP")))
            .execute()
    }

    companion object {
        private val ACTIVE_STATUSES = arrayOf("BACKUP_VERIFYING", "LOCKED", "CLEANING", "REBUILDING", "VERIFYING")
        private val COUNT_TABLES = listOf(
            "wechat_messages",
            "work_order_records",
            "work_order_people",
            "work_order_vehicles",
            "work_order_images",
            "wechat_attachment_upload_tasks",
            "wechat_sync_batches",
            "wechat_sync_runs",
            "wechat_sync_watermarks",
            "work_order_catalog_changes",
            "wechat_message_catalog_changes",
            "client_attachment_cache_status",
            "client_attachment_cache_summary",
        )
        private val CLEAN_TABLES = listOf(
            "client_attachment_cache_status",
            "client_attachment_cache_summary",
            "work_order_people",
            "work_order_vehicles",
            "work_order_images",
            "wechat_attachment_upload_tasks",
            "wechat_sync_watermarks",
            "wechat_sync_batches",
            "wechat_sync_runs",
            "work_order_records",
            "wechat_messages",
            "work_order_catalog_changes",
            "wechat_message_catalog_changes",
        )
    }
}

@Serializable
internal data class WechatRebuildRunResponse(
    val runId: String,
    val actorId: Long,
    val status: String,
    val createdAt: String,
    val lockedAt: String? = null,
    val expiresAt: String,
    val completedAt: String? = null,
    val backupPath: String? = null,
    val backupSha256: String? = null,
    val previewReport: JsonObject = buildJsonObject { },
    val deletedCounts: JsonObject = buildJsonObject { },
    val fileReport: JsonObject = buildJsonObject { },
    val lastError: String? = null,
)

@Serializable
internal data class WechatCollectorRebuildStatus(val rebuildGeneration: Long, val rebuildState: String? = null)

@Serializable
internal data class WechatBackupResponse(
    val id: String,
    val createdAt: String,
    val sizeBytes: Long,
    val sha256: String,
    val verified: Boolean,
)

@Serializable
internal data class WechatBackupRestoreResponse(
    val backupId: String,
    val accepted: Boolean,
    val message: String,
)
