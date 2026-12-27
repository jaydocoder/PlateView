package com.jaydocoder.plateview.data.workorder

/** 每个目录独立持有一份缓存；只锁内存操作，不在锁内访问数据库。 */
internal class EpochSearchResultCache<T>(capacity: Int) {
    private data class Key(val user: Long, val revision: Long, val keyword: String, val limit: Int)
    private val values = object : LinkedHashMap<Key, List<T>>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, List<T>>?): Boolean = size > capacity
    }
    private var global = 0L
    private val users = mutableMapOf<Long, Long>()
    private val clearing = mutableSetOf<Long?>()

    @Synchronized
    fun ticket(user: Long): Pair<Long, Long?>? = if (null in clearing || user in clearing) null else global to users[user]

    suspend fun search(user: Long, keyword: String, limit: Int, revision: suspend () -> Long,
                       onHit: (List<T>) -> Unit = {}, load: suspend () -> List<T>): List<T> {
        val ticket = synchronized(this) {
            if (null in clearing || user in clearing) return emptyList()
            global to users[user]
        }
        val key = Key(user, revision(), keyword, limit)
        synchronized(this) {
            if (ticket.first != global || ticket.second != users[user]) return emptyList()
            values[key]?.let { onHit(it); return it }
        }
        val rows = load()
        return synchronized(this) {
            if (ticket.first != global || ticket.second != users[user]) emptyList()
            else rows.also { values[key] = it }
        }
    }

    /** 调用方串行化同目录清理。磁盘删除失败时保持关闭，直到重试成功。 */
    suspend fun invalidate(user: Long?, delete: suspend () -> Unit) {
        synchronized(this) {
            clearing.add(user)
            if (user == null) { global++; users.clear(); values.clear() }
            else { users[user] = (users[user] ?: 0) + 1; values.keys.removeAll { it.user == user } }
        }
        delete()
        synchronized(this) { if (user == null) clearing.clear() else clearing.remove(user) }
    }
}
