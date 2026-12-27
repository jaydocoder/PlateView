package com.jaydocoder.plateview.data.workorder

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal val WORK_ORDER_CACHE_MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        for (field in listOf("orderGeneration", "messageGeneration")) {
            db.execSQL("ALTER TABLE work_order_catalog_state ADD COLUMN $field INTEGER NOT NULL DEFAULT 0")
        }
        for ((table, id) in listOf("work_order_cache" to "recordId", "wechat_message_cache" to "messageId")) {
            val fts = if (id == "recordId") "work_order_search_fts" else "wechat_message_search_fts"
            val indices = db.query("SELECT sql FROM sqlite_master WHERE type='index' AND tbl_name='$table' AND sql IS NOT NULL").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            // 历史迁移添加的列可能有默认值；按旧表实际列名复制，不依赖物理列序。
            val fields = db.query("PRAGMA table_info($table)").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(1) to (c.getString(2) + if (c.getInt(3) == 1) " NOT NULL" else "")) }
            }
            val names = fields.joinToString { it.first }
            val definitions = fields.joinToString { (name, type) -> "$name $type" }
            db.execSQL("CREATE TABLE ${table}_new ($definitions, generation INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(userId,generation,$id))")
            db.execSQL("INSERT INTO ${table}_new ($names) SELECT $names FROM $table")
            db.execSQL("DROP TABLE $table")
            db.execSQL("DROP TABLE IF EXISTS $fts")
            db.execSQL("ALTER TABLE ${table}_new RENAME TO $table")
            indices.forEach { db.execSQL(it) }
        }
    }
}
