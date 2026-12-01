package app.smartdisplay.calendar

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.smartdisplay.util.InternetConnectivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * 連携済みなら、起動直後と毎時 0/15/30/45 分に Google Calendar を取り直す。
 * メニュー表示・画面の更新ボタンとも別に動く。
 */
class CalendarRefreshMonitor(
    context: Context,
    private val settings: CalendarSettings,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    private val appContext = context.applicationContext
    private val repository = CalendarRepository(appContext, zoneId)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var loopJob: Job? = null

    fun start() {
        if (loopJob?.isActive == true) {
            return
        }
        loopJob = scope.launch {
            try {
                refreshOnce()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
            }
            while (isActive) {
                delay(millisUntilNextQuarterHour(LocalDateTime.now(zoneId)))
                try {
                    refreshOnce()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                }
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private suspend fun refreshOnce() {
        if (!repository.isLinked()) {
            return
        }
        if (!InternetConnectivity.hasInternet()) {
            return
        }
        val auth = GoogleCalendarAuth.accessToken(appContext)
        val token = (auth as? GoogleCalendarAuth.AuthResult.Ready)?.accessToken ?: return
        val disabledIds = settings.disabledCalendarIds
        runCalendarFetch {
            repository.refresh(token, disabledIds)
        }
    }
}

/** 次の 0/15/30/45 分までの待ち時間（ミリ秒）。ちょうどその分なら次の枠へ。 */
internal fun millisUntilNextQuarterHour(now: LocalDateTime): Long {
    val base = now.truncatedTo(ChronoUnit.MINUTES)
    val next = when (val minute = base.minute) {
        in 0 until 15 -> base.withMinute(15)
        in 15 until 30 -> base.withMinute(30)
        in 30 until 45 -> base.withMinute(45)
        else -> base.truncatedTo(ChronoUnit.HOURS).plusHours(1)
    }
    return Duration.between(now, next).toMillis().coerceAtLeast(1L)
}

@Composable
fun rememberCalendarRefreshMonitor(
    settings: CalendarSettings,
): CalendarRefreshMonitor {
    val context = LocalContext.current
    val monitor = remember(settings) {
        CalendarRefreshMonitor(
            context = context.applicationContext,
            settings = settings,
        )
    }
    DisposableEffect(monitor) {
        monitor.start()
        onDispose { monitor.release() }
    }
    return monitor
}
