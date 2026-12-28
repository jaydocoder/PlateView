package com.jaydocoder.plateview.feature.consistency

import android.os.SystemClock
import kotlin.random.Random
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** 唯一消费者；提醒只提前检查，不推迟已安排的轮询。非空结果为失败后最短等待毫秒数。 */
internal suspend fun runForegroundChecks(
    wake: ReceiveChannel<Unit>,
    now: () -> Long = SystemClock::elapsedRealtime,
    interval: () -> Long = { Random.nextLong(10_000, 15_001) },
    check: suspend () -> Long?,
) {
    var due = now()
    while (currentCoroutineContext().isActive) {
        val remaining = due - now()
        if (remaining > 0) withTimeoutOrNull(remaining) { wake.receive() }
        val start = now()
        if (start >= due) due = start + interval()
        wake.tryReceive()
        val retry = check()
        if (retry != null) {
            delay(retry)
            due = now()
        } else {
            delay((start + 250 - now()).coerceAtLeast(0))
        }
    }
}
