package com.jaydocoder.plateview.server.infrastructure.web

import java.security.SecureRandom

internal class RequestIdRangeAllocator(
    private val blockSize: Long,
    private val nextBlock: () -> LongRange,
) {
    init {
        require(blockSize > 0) { "号段大小必须大于0" }
    }

    @Volatile
    private var next = 0L

    @Volatile
    private var last = -1L

    @Synchronized
    fun nextId(): Long {
        if (last < next) {
            val block = nextBlock()
            require(block.first > 0 && block.last >= block.first && block.last - block.first + 1 <= blockSize) {
                "数据库返回的请求编号号段无效"
            }
            require(block.first > last) { "数据库返回的请求编号号段与已领取号段重叠" }
            next = block.first
            last = block.last
        }
        return next++
    }
}

internal object TraceContext {
    private val traceParentPattern = Regex("^[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$")
    private val random = SecureRandom()

    fun fromTraceparent(value: String?): Pair<String, String>? {
        if (value == null || !traceParentPattern.matches(value)) return null
        val traceId = value.substring(3, 35)
        if (traceId == "0".repeat(32)) return null
        return traceId to value.substring(36, 52)
    }

    fun generateTraceId(): String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
}
