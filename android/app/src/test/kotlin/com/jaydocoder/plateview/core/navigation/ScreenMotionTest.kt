package com.jaydocoder.plateview.core.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenMotionTest {
    @Test
    fun 底栏切换只淡化而详情往返保持方向() {
        assertEquals(0, screenMotionOffset(400, betweenTabs = true, returning = false, entering = true))
        assertEquals(80, screenMotionOffset(400, betweenTabs = false, returning = false, entering = true))
        assertEquals(-40, screenMotionOffset(400, betweenTabs = false, returning = false, entering = false))
        assertEquals(-40, screenMotionOffset(400, betweenTabs = false, returning = true, entering = true))
        assertEquals(80, screenMotionOffset(400, betweenTabs = false, returning = true, entering = false))
    }
}
