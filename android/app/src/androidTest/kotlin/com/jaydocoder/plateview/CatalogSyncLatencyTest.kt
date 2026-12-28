package com.jaydocoder.plateview

import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.json.JSONObject

class CatalogSyncLatencyTest {
    @get:Rule val ui = createEmptyComposeRule()

    private fun post(path: String): String {
        val http = URL(BuildConfig.API_BASE_URL + "fixture/" + path).openConnection() as HttpURLConnection
        return try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 5000
            http.readTimeout = 15000
            http.requestMethod = "POST"
            check(http.responseCode == 200)
            http.inputStream.bufferedReader().use { it.readText() }
        } finally { http.disconnect() }
    }

    @Test fun 首页自动重查() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("latencyMode"))
        check(BuildConfig.APPLICATION_ID.matches(Regex("com\\.jaydocoder\\.plateview\\.latency[a-z0-9]+")))
        check(BuildConfig.API_BASE_URL.matches(Regex("http://127\\.0\\.0\\.1:[0-9]+/")))
        val mode = args.getString("latencyMode")!!
        val count = args.getString("rounds")!!.toInt()
        require(count in 1..1_000) { "每目录样本数须为 1–1000" }
        require(mode == BuildConfig.CATALOG_SYNC_MODE ||
            (mode == "dual-fallback" && BuildConfig.CATALOG_SYNC_MODE == "dual")) { "计时模式与构建配置不符" }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val output = context.filesDir.resolve("samples.jsonl")
        check(output.createNewFile())
        var failures = 0
        ActivityScenario.launch(MainActivity::class.java).use {
            it.onActivity { activity ->
                activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            val inputs = ui.onAllNodes(hasSetTextAction())
            ui.waitUntil(20000) { inputs.fetchSemanticsNodes().size == 2 }
            inputs[0].performTextReplacement("latency")
            inputs[1].performTextReplacement(post("start"))
            ui.onNodeWithText("立即登录").performScrollTo().performClick()
            val field = ui.onNodeWithTag("search_input")
            ui.waitUntil(30_000) { field.isDisplayed() }
            field.performTextReplacement("新H00001")
            ui.waitUntil(60_000) { ui.onNodeWithText("核验就绪").isDisplayed() }
            val tags = mapOf("vehicle" to "candidate", "order" to "work_order", "chat" to "wechat_message")
            val random = Random(5572)
            var n = 10000
            repeat(count) { round ->
                for ((kind, prefix) in tags) {
                    n++
                    val row = JSONObject().put("mode", mode).put("catalog", kind).put("id", n)
                        .put("status", "failure").put("source", "unknown")
                    try {
                        field.performTextReplacement("新H$n")
                        Thread.sleep(500)
                        val empty = ui.onNodeWithText(context.getString(R.string.search_empty))
                        ui.waitUntil(15000) { empty.isDisplayed() }
                        if (round > 0) Thread.sleep(random.nextLong(if (mode == "legacy") 60000L else 15000L))
                        empty.assertIsDisplayed()
                        field.assertTextContains("新H$n")
                        val start = SystemClock.elapsedRealtimeNanos()
                        fun elapsed() = (SystemClock.elapsedRealtimeNanos() - start) / 1e6
                        val id = post("$kind/$n").toLong()
                        row.put("ack", elapsed())
                        val result = ui.onNodeWithTag("${prefix}_$id")
                        var previous = 0.0
                        while (true) {
                            val probe = elapsed()
                            val visible = result.isDisplayed()
                            val now = elapsed()
                            row.put("error", now - previous)
                            if (now > 60000) {
                                row.put("status", "timeout")
                                break
                            }
                            if (visible) {
                                field.assertTextContains("新H$n")
                                row.put("ui", now).put("status", "ok")
                                break
                            }
                            previous = probe
                            Thread.sleep(100)
                        }
                    } catch (error: InterruptedException) {
                        throw error
                    } catch (error: Exception) {
                        row.put("errorType", error.javaClass.simpleName)
                    } catch (error: AssertionError) {
                        row.put("errorType", error.javaClass.simpleName)
                    } finally {
                        if (row.getString("status") == "failure") failures++
                        output.appendText("$row\n")
                    }
                }
            }
        }
        check(failures == 0) { "有 $failures 条样本执行失败，详情见计时记录" }
    }
}
