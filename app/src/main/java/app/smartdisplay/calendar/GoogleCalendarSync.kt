package app.smartdisplay.calendar

import android.Manifest
import android.accounts.Account
import android.content.ContentResolver
import android.content.Context
import android.content.SyncRequest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.CalendarContract
import android.util.Log
import androidx.core.content.ContextCompat
import app.smartdisplay.util.InternetConnectivity
import kotlinx.coroutines.delay

/**
 * 端末の Google カレンダー同期を手動で起こし、完了（またはタイムアウト）まで待つ。
 * アカウントは READ_CALENDAR で見えるカレンダー行から取る。
 */
internal object GoogleCalendarSync {
    private const val Tag = "GoogleCalendarSync"
    private const val GoogleAccountType = "com.google"
    private const val Authority = CalendarContract.AUTHORITY
    private const val DefaultTimeoutMs = 15_000L
    private const val PollIntervalMs = 200L
    /** 同期状態が見えない／すぐ始まらないときでも、反映を待つ最短時間 */
    private const val MinWaitWhenUnobservedMs = 5_000L
    private const val SettleAfterDoneMs = 400L

    suspend fun syncAndWait(
        context: Context,
        timeoutMs: Long = DefaultTimeoutMs,
    ) {
        try {
            if (!InternetConnectivity.hasInternet()) {
                return
            }
            if (!hasCalendarPermission(context)) {
                return
            }
            val accounts = googleAccounts(context)
            if (accounts.isEmpty()) {
                Log.w(Tag, "no Google calendar accounts found")
                return
            }
            accounts.forEach { account ->
                prepareAccount(account)
                requestCalendarSync(account)
            }
            waitForSync(accounts, timeoutMs)
        } catch (error: SecurityException) {
            Log.w(Tag, "calendar sync blocked", error)
        } catch (error: Exception) {
            Log.w(Tag, "calendar sync failed", error)
        }
    }

    private fun prepareAccount(account: Account) {
        runCatching {
            if (ContentResolver.getIsSyncable(account, Authority) <= 0) {
                ContentResolver.setIsSyncable(account, Authority, 1)
            }
            if (!ContentResolver.getSyncAutomatically(account, Authority)) {
                ContentResolver.setSyncAutomatically(account, Authority, true)
            }
        }.onFailure { error ->
            Log.w(Tag, "prepareAccount failed for ${account.name}", error)
        }
    }

    private fun requestCalendarSync(account: Account) {
        val extras = Bundle().apply {
            putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_IGNORE_SETTINGS, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_IGNORE_BACKOFF, true)
        }
        runCatching {
            val request = SyncRequest.Builder()
                .setSyncAdapter(account, Authority)
                .setExpedited(true)
                .setManual(true)
                .syncOnce()
                .setExtras(extras)
                .build()
            ContentResolver.requestSync(request)
        }.recoverCatching {
            ContentResolver.requestSync(account, Authority, extras)
        }.onFailure { error ->
            Log.w(Tag, "requestSync failed for ${account.name}", error)
        }
    }

    private suspend fun waitForSync(accounts: List<Account>, timeoutMs: Long) {
        val startedAt = SystemClock.elapsedRealtime()
        var sawBusy = false
        while (SystemClock.elapsedRealtime() - startedAt < timeoutMs) {
            val busy = accounts.any { account -> isSyncBusy(account) }
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (busy) {
                sawBusy = true
            } else if (sawBusy) {
                delay(SettleAfterDoneMs)
                return
            } else if (elapsed >= MinWaitWhenUnobservedMs) {
                // 状態が取れない端末でも、requestSync 後に数秒は待ってから読む
                return
            }
            delay(PollIntervalMs)
        }
    }

    private fun isSyncBusy(account: Account): Boolean {
        return runCatching {
            ContentResolver.isSyncPending(account, Authority) ||
                ContentResolver.isSyncActive(account, Authority)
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
