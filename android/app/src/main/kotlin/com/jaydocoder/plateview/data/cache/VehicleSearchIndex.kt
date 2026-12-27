package com.jaydocoder.plateview.data.cache

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import com.jaydocoder.plateview.domain.vehicle.VehicleCandidate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class VehicleSearchIndex @Inject constructor(private val database: VehicleCacheDatabase) {
    private var available: Boolean? = null

    @Synchronized
    private fun ready(): Boolean = available ?: install(database.openHelper.writableDatabase).also { available = it }

    suspend fun search(user: Long, keyword: String, limit: Int): List<VehicleCandidate> = withContext(Dispatchers.IO) {
        val indexed = keyword.codePointCount(0, keyword.length) >= 3 && ready()
        database.vehicleCacheDao().searchSummaries(query(user, keyword, limit, indexed))
    }

    companion object {
        /** 旧行与触发器一次性安装；无全文模块的设备不改动主表。 */
        internal fun install(db: SupportSQLiteDatabase): Boolean {
            val ownTransaction = !db.inTransaction()
            if (ownTransaction) db.beginTransaction()
            try {
                val exists = db.query("SELECT 1 FROM sqlite_master WHERE name='vehicle_search_fts'").use { it.moveToFirst() }
                if (!exists) {
                    try {
                        db.execSQL("CREATE VIRTUAL TABLE vehicle_search_fts USING fts5(searchableText, content='vehicle_snapshot_cache', content_rowid='rowid', tokenize='trigram')")
                    } catch (e: RuntimeException) {
                        val message = e.message.orEmpty()
                        if (message.contains("no such module", true) || message.contains("tokenizer", true)) return false
                        throw e
                    }
                    db.execSQL("INSERT INTO vehicle_search_fts(vehicle_search_fts) VALUES('rebuild')")
                    val del = "INSERT INTO vehicle_search_fts(vehicle_search_fts,rowid,searchableText) VALUES('delete',old.rowid,old.searchableText);"
                    val add = "INSERT INTO vehicle_search_fts(rowid,searchableText) VALUES(new.rowid,new.searchableText);"
                    db.execSQL("CREATE TRIGGER vehicle_search_ai AFTER INSERT ON vehicle_snapshot_cache BEGIN $add END")
                    db.execSQL("CREATE TRIGGER vehicle_search_ad AFTER DELETE ON vehicle_snapshot_cache BEGIN $del END")
                    db.execSQL("CREATE TRIGGER vehicle_search_au AFTER UPDATE OF searchableText ON vehicle_snapshot_cache WHEN old.searchableText <> new.searchableText BEGIN $del $add END")
                }
                if (ownTransaction) db.setTransactionSuccessful()
                return true
            } finally {
                if (ownTransaction) db.endTransaction()
            }
        }

        internal fun query(user: Long, keyword: String, limit: Int, indexed: Boolean): SimpleSQLiteQuery {
            val scope = "userId=? AND generation=(SELECT activeGeneration FROM vehicle_catalog_state WHERE userId=?)"
            val prefix = keyword.replace("[", "[[]").replace("?", "[?]").replace("*", "[*]") + "*"
            val textMatches = if (indexed) "SELECT rowid FROM vehicle_search_fts WHERE vehicle_search_fts MATCH ?" else
                "SELECT rowid FROM vehicle_snapshot_cache WHERE $scope AND instr(searchableText, ?) > 0"
            val args = mutableListOf<Any>(user, user, prefix)
            if (indexed) args.add("\"${keyword.replace("\"", "\"\"")}\"") else args.addAll(listOf(user, user, keyword))
            args.addAll(listOf(user, user, keyword, prefix, limit.coerceIn(1, 50)))
            return SimpleSQLiteQuery("""
                WITH hits(hit) AS (
                    SELECT rowid FROM vehicle_snapshot_cache WHERE $scope AND normalizedPlate GLOB ?
                    UNION $textMatches
                )
                SELECT vehicleId AS id, plateNumber, category, categoryLabel, organizationName, plateColor, status, detailAccessible
                FROM hits CROSS JOIN vehicle_snapshot_cache AS v ON v.rowid = hits.hit
                WHERE $scope AND status <> 'DELETED' ORDER BY (status='ACTIVE') DESC, (category='RESIDENT') DESC,
                    CASE WHEN normalizedPlate=? THEN 0 WHEN normalizedPlate GLOB ? THEN 1 ELSE 2 END,
                    length(normalizedPlate), normalizedPlate, vehicleId LIMIT ?
            """.trimIndent(), args.toTypedArray())
        }
    }
}
