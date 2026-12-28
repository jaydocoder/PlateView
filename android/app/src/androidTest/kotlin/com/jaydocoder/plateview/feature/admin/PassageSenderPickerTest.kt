package com.jaydocoder.plateview.feature.admin

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.jaydocoder.plateview.domain.admin.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PassageSenderPickerTest {
    @get:Rule val compose = createComposeRule()

    @Test fun 按群搜索以稳定账号多选不重复添加() {
        val added = mutableListOf<String>()
        val queries = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val group = WechatSyncSource("orders", "单子接收群", "OK", null, null, null, 0, null)
        compose.setContent {
            MaterialTheme {
                PassageSenderPicker(listOf(group, group.copy(sourceKey = "other", displayName = "另一个群")), setOf("fixture-old"), { source, query, _ ->
                    queries.add(source to query)
                    PassageCandidatePage(listOf("old", "one", "two").map { PassageCandidate("fixture-$it", "同名") }, false)
                }, { people -> added.addAll(people.map { it.senderUsername }) }, {})
            }
        }
        compose.onNodeWithText("选择微信群").performClick()
        compose.onNodeWithText("单子接收群").performClick()
        compose.onNodeWithText("搜索昵称或微信账号").performTextInput("同名")
        compose.waitUntil(5000) { ("orders" to "同名") in queries }
        compose.onNode(hasText("fixture-old") and isToggleable()).assertIsNotEnabled()
        for (id in listOf("one", "two")) compose.onNode(hasText("fixture-$id") and isToggleable()).performScrollTo().performClick()
        compose.onNodeWithText("添加（2）").performClick()
        compose.runOnIdle { assertEquals(setOf("fixture-one", "fixture-two"), added.toSet()) }
    }
}
