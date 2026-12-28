package com.jaydocoder.plateview.data.workorder

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

internal val WORK_ORDER_CACHE_MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 旧版运行时创建的索引不属于 Room 表结构，校验后由搜索初始化按需重建。
        db.execSQL("DROP INDEX IF EXISTS work_order_cache_row_window")
        db.execSQL("DROP INDEX IF EXISTS wechat_message_cache_row_window")
        db.execSQL("DROP INDEX IF EXISTS work_order_latest_generation_group")
        db.execSQL("ALTER TABLE work_order_cache ADD COLUMN passageSenderAlias TEXT")
        db.execSQL("ALTER TABLE wechat_message_cache ADD COLUMN passageSenderAlias TEXT")
        // 历史摘要无法从昵称推断身份，显式重新获取服务端名单匹配结果。
        db.execSQL("UPDATE work_order_catalog_state SET orderNeedsRebuild = orderNeedsRebuild OR catalogVersion > 0, messageNeedsRebuild = messageNeedsRebuild OR messageCatalogVersion > 0")
    }
}

internal val WORK_ORDER_CACHE_MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE work_order_catalog_state ADD COLUMN orderNeedsRebuild INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE work_order_catalog_state ADD COLUMN messageNeedsRebuild INTEGER NOT NULL DEFAULT 0")
        // 旧版本未记录修订号的来源，保留旧代可读，首次核验时按目录重新建立可信快照。
        db.execSQL("UPDATE work_order_catalog_state SET orderNeedsRebuild = catalogVersion > 0, messageNeedsRebuild = messageCatalogVersion > 0")
    }
}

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
