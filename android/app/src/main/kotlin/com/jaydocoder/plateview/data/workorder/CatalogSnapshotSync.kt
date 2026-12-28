package com.jaydocoder.plateview.data.workorder

internal data class CatalogDelta<T>(val revision: Long, val version: Long, val id: Long, val more: Boolean, val full: Boolean, val rows: List<T>, val removed: List<Long>)
internal data class CatalogPage<T>(val revision: Long, val next: Long?, val more: Boolean, val rows: List<T>)

/** 每个目录单独发布。网络调用在数据库事务之外，仅保留当前页。 */
internal suspend fun <T> syncCatalogSnapshot(
    local: Long, target: Long, active: Long, repairLegacy: Boolean = false,
    changes: suspend (Long, Long) -> CatalogDelta<T>, full: suspend (Long) -> CatalogPage<T>,
    idOf: (T) -> Long, discardOthers: suspend (Long) -> Unit, cloneActive: suspend (Long) -> Unit,
    apply: suspend (Long, List<T>, List<Long>, Boolean) -> Unit,
): Boolean {
    check(target >= 0 && (repairLegacy || target >= local)) { "目标目录版本落后于本地" }
    discardOthers(active)
    if (!repairLegacy && target == local) return false
    val staging = active + 1
    var version = local
    var id = 0L
    var staged = false
    var changed = false
    while (true) {
        val delta = if (repairLegacy) null else changes(version, id)
        check(delta == null || delta.revision == target) { "增量目录版本发生变化" }
        if (delta == null || delta.full) {
            if (staged) discardOthers(active)
            var cursor = 0L
            while (true) {
                val page = full(cursor)
                check(page.revision == target) { "全量目录版本发生变化" }
                var last = cursor
                for (row in page.rows) {
                    val next = idOf(row)
                    check(next > last) { "全量目录记录未按游标前进" }
                    last = next
                }
                check(!page.more || (last > cursor && page.next == last)) { "全量目录游标异常" }
                apply(staging, page.rows, emptyList(), !page.more)
                if (!page.more) break
                cursor = last
            }
            discardOthers(staging)
            return true
        }
        check(delta.version in version..target && (!delta.more || delta.version > version || delta.id > id)) { "增量目录游标异常" }
        if (delta.more && !staged) { cloneActive(staging); staged = true }
        apply(if (staged) staging else active, delta.rows, delta.removed, !delta.more)
        changed = changed || delta.rows.isNotEmpty() || delta.removed.isNotEmpty()
        if (!delta.more) break
        version = delta.version
        id = delta.id
    }
    if (staged) discardOthers(staging)
    return changed
}
