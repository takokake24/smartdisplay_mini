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
import java.time.ZoneId

/**
 * 連携済みなら、起動後すぐと、その後15分ごとに Google Calendar を取り直す。
 * メニュー表示・画面の更新ボタンとは別に動く。
 */
class CalendarRefreshMonitor(
    context: Context,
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
            while (isActive) {
                try {
                    refreshOnce()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                }
                delay(RefreshIntervalMs)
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
        runCalendarFetch {
            repository.refresh(token)
        }
    }

    private companion object {
        const val RefreshIntervalMs = 15L * 60L * 1000L
    }
}

@Composable
fun rememberCalendarRefreshMonitor(): CalendarRefreshMonitor {
    val context = LocalContext.current
    val monitor = remember {
        CalendarRefreshMonitor(context.applicationContext)
    }
    DisposableEffect(monitor) {
        monitor.start()
        onDispose { monitor.release() }
    }
    return monitor
}
