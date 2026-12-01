package app.smartdisplay.calendar

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** ブロッキングなカレンダー取得を、指定時間で打ち切る。 */
internal suspend fun <T> runCalendarFetch(
    timeoutMs: Long = CalendarFetchTimeoutMs,
    block: () -> T,
): T? {
    return withContext(Dispatchers.IO) {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable { block() })
            try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                future.cancel(true)
                null
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
        } finally {
            executor.shutdownNow()
        }
    }
}

internal const val CalendarFetchTimeoutMs = 45_000L
