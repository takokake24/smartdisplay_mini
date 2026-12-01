package app.smartdisplay.calendar

import android.Manifest
import android.accounts.Account
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.CalendarContract
import android.util.Log
import androidx.core.content.ContextCompat
import app.smartdisplay.util.InternetConnectivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google カレンダーのクラウド同期を起こし、完了（またはタイムアウト）まで待つ。
 *
 * 端末の予定は [CalendarContract.AUTHORITY] を読む。
 * クラウド取得は Google カレンダーアプリの [GoogleCalendarAuthority] が
 * MANUAL_REFRESH / run_sync 付きで動くときに行われる。
 *
 * 一部端末では他アプリからの requestSync が無視されるため、
 * 同期が始まらなければ Google カレンダーを一瞬起動して同期を促す。
 */
internal object GoogleCalendarSync {
    private const val Tag = "GoogleCalendarSync"
    private const val GoogleAccountType = "com.google"
    private const val GoogleCalendarPackage = "com.google.android.calendar"
    private const val ProviderAuthority = CalendarContract.AUTHORITY
    private const val GoogleCalendarAuthority = "com.google.android.calendar"
    private const val DefaultTimeoutMs = 25_000L
    private const val PollIntervalMs = 200L
    private const val BusyObservationMs = 1_500L
    private const val MinWaitWhenUnobservedMs = 8_000L
    private const val SettleAfterDoneMs = 500L
    private const val CalendarNudgeMs = 2_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    suspend fun syncAndWait(
        context: Context,
        timeoutMs: Long = DefaultTimeoutMs,
    ) {
        val appContext = context.applicationContext
        val job = synchronized(this) {
            running?.takeIf { it.isActive } ?: scope.async {
                runSync(appContext, timeoutMs)
            }.also { running = it }
        }
        job.join()
    }

    private suspend fun runSync(context: Context, timeoutMs: Long) {
        try {
            if (!InternetConnectivity.hasInternet()) {
                Log.i(Tag, "skip sync: offline")
                return
            }
            if (!hasCalendarPermission(context)) {
                Log.i(Tag, "skip sync: no calendar permission")
                return
            }
            val accounts = googleAccounts(context)
            if (accounts.isEmpty()) {
                Log.w(Tag, "no Google calendar accounts found")
                return
            }
            Log.i(Tag, "sync start accounts=${accounts.map { it.name }}")
            accounts.forEach { account ->
                prepareAccount(account, ProviderAuthority)
                prepareAccount(account, GoogleCalendarAuthority)
                requestCalendarSync(account, ProviderAuthority, providerExtras())
                requestCalendarSync(account, GoogleCalendarAuthority, googleManualRefreshExtras())
            }
            if (!waitUntilBusy(accounts, BusyObservationMs)) {
                Log.w(Tag, "requestSync did not become busy; nudging Google Calendar app")
                nudgeGoogleCalendarApp(context)
            }
            waitForSync(context, accounts, timeoutMs)
            Log.i(Tag, "sync wait finished")
        } catch (error: SecurityException) {
            Log.w(Tag, "calendar sync blocked", error)
        } catch (error: Exception) {
            Log.w(Tag, "calendar sync failed", error)
        }
    }

    private fun prepareAccount(account: Account, authority: String) {
        runCatching {
            if (ContentResolver.getIsSyncable(account, authority) <= 0) {
                ContentResolver.setIsSyncable(account, authority, 1)
            }
            if (!ContentResolver.getSyncAutomatically(account, authority)) {
                ContentResolver.setSyncAutomatically(account, authority, true)
            }
        }.onFailure { error ->
            Log.w(Tag, "prepareAccount failed for ${account.name} $authority", error)
        }
    }

    private fun providerExtras(): Bundle {
        return Bundle().apply {
            putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_IGNORE_SETTINGS, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_IGNORE_BACKOFF, true)
        }
    }

    /**
     * Google カレンダーアプリ自身が手動更新時に渡している extras に合わせる。
     * dumpsys content の MANUAL_REFRESH 履歴と同じキー。
     */
    private fun googleManualRefreshExtras(): Bundle {
        return Bundle().apply {
            putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_IGNORE_SETTINGS, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_IGNORE_BACKOFF, true)
            putBoolean("run_sync", true)
            putInt("MANUAL_REFRESH", 1)
            putInt("SYSTEM_SYNC", 1)
            putInt("LOCAL_CHANGES", 1)
            putInt("APP_STARTUP_REFRESH", 1)
        }
    }

    private fun requestCalendarSync(account: Account, authority: String, extras: Bundle) {
        runCatching {
            ContentResolver.requestSync(account, authority, extras)
            val pending = runCatching {
                ContentResolver.isSyncPending(account, authority)
            }.getOrNull()
            val active = runCatching {
                ContentResolver.isSyncActive(account, authority)
            }.getOrNull()
            Log.i(Tag, "requestSync ${account.name} $authority pending=$pending active=$active")
        }.onFailure { error ->
            Log.w(Tag, "requestSync failed for ${account.name} $authority", error)
        }
    }

    private suspend fun waitUntilBusy(accounts: List<Account>, timeoutMs: Long): Boolean {
        val authorities = listOf(GoogleCalendarAuthority, ProviderAuthority)
        val startedAt = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startedAt < timeoutMs) {
            val busy = accounts.any { account ->
                authorities.any { authority -> isSyncBusy(account, authority) }
            }
            if (busy) {
                return true
            }
            delay(PollIntervalMs)
        }
        return false
    }

    private suspend fun nudgeGoogleCalendarApp(context: Context) {
        val pm = context.packageManager
        val calendarLaunch = pm.getLaunchIntentForPackage(GoogleCalendarPackage) ?: run {
            Log.w(Tag, "Google Calendar app not installed")
            return
        }
        calendarLaunch.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_NO_ANIMATION or
                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                Intent.FLAG_ACTIVITY_NO_HISTORY,
        )
        val returnLaunch = pm.getLaunchIntentForPackage(context.packageName) ?: return
        returnLaunch.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_NO_ANIMATION or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        withContext(Dispatchers.Main) {
            runCatching { context.startActivity(calendarLaunch) }
                .onFailure { error -> Log.w(Tag, "failed to start Google Calendar", error) }
        }
        delay(CalendarNudgeMs)
        withContext(Dispatchers.Main) {
            runCatching { context.startActivity(returnLaunch) }
                .onFailure { error -> Log.w(Tag, "failed to return to app", error) }
        }
    }

    private suspend fun waitForSync(
        context: Context,
        accounts: List<Account>,
        timeoutMs: Long,
    ) {
        val authorities = listOf(GoogleCalendarAuthority, ProviderAuthority)
        val providerChanged = AtomicBoolean(false)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                providerChanged.set(true)
            }
        }
        withContext(Dispatchers.Main.immediate) {
            context.contentResolver.registerContentObserver(
                CalendarContract.Events.CONTENT_URI,
                true,
                observer,
            )
        }
        try {
            val startedAt = SystemClock.elapsedRealtime()
            var sawBusy = false
            while (SystemClock.elapsedRealtime() - startedAt < timeoutMs) {
                if (providerChanged.get()) {
                    Log.i(Tag, "provider changed")
                    delay(SettleAfterDoneMs)
                    return
                }
                val busy = accounts.any { account ->
                    authorities.any { authority -> isSyncBusy(account, authority) }
                }
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                if (busy) {
                    sawBusy = true
                } else if (sawBusy) {
                    Log.i(Tag, "sync became idle")
                    delay(SettleAfterDoneMs)
                    return
                } else if (elapsed >= MinWaitWhenUnobservedMs) {
                    Log.i(Tag, "sync status not observed; waited ${elapsed}ms")
                    return
                }
                delay(PollIntervalMs)
            }
            Log.i(Tag, "sync wait timed out")
        } finally {
            withContext(Dispatchers.Main.immediate) {
                context.contentResolver.unregisterContentObserver(observer)
            }
        }
    }

    private fun isSyncBusy(account: Account, authority: String): Boolean {
        return runCatching {
            ContentResolver.isSyncPending(account, authority) ||
                ContentResolver.isSyncActive(account, authority)
        }.getOrDefault(false)
    }

    private fun hasCalendarPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALENDAR,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun googleAccounts(context: Context): List<Account> {
        val resolver = context.contentResolver
        val projection = arrayOf(
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE,
        )
        val selection = "${CalendarContract.Calendars.ACCOUNT_TYPE} = ?"
        val selectionArgs = arrayOf(GoogleAccountType)
        val found = linkedMapOf<String, Account>()
        resolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null,
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.ACCOUNT_NAME)
            val typeIdx = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.ACCOUNT_TYPE)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIdx)?.takeIf { it.isNotBlank() } ?: continue
                val type = cursor.getString(typeIdx)?.takeIf { it.isNotBlank() } ?: continue
                found.putIfAbsent(name, Account(name, type))
            }
        }
        return found.values.toList()
    }
}
