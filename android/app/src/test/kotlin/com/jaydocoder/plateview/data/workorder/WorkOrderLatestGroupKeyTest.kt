package com.jaydocoder.plateview.data.workorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WorkOrderLatestGroupKeyTest {
    @Test
    fun 无单号按记录隔离且不与真实单号冲突() {
        val missing = workOrderLatestGroupKey(7, "source-a", 2026, null, 61)
        assertEquals("record|7|61", missing)
        assertEquals("record|7|62", workOrderLatestGroupKey(7, "source-a", 2026, "   ", 62))
        assertNotEquals(missing, workOrderLatestGroupKey(7, "source-a", 2026, "__record_61", 63))
    }

    @Test
    fun 有单号去除两侧空白后保持现有分组格式() {
        assertEquals("7|source-a|2026|0924001", workOrderLatestGroupKey(7, "source-a", 2026, " 0924001 ", 63))
    }
}
