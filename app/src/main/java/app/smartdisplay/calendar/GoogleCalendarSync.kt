package app.smartdisplay.calendar

import android.Manifest
import android.accounts.Account
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import app.smartdisplay.util.InternetConnectivity
import kotlinx.coroutines.delay

/**
 * 端末の Google カレンダー同期を手動で起こし、完了（またはタイムアウト）まで待つ。
 * アカウントは READ_CALENDAR で見えるカレンダー行から取る。
 */
internal object GoogleCalendarSync {
    private const val GoogleAccountType = "com.google"
    private const val DefaultTimeoutMs = 12_000L
    private const val PollIntervalMs = 150L
    private const val IdleGraceMs = 750L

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
                return
            }
            val extras = Bundle().apply {
                putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
                putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
            }
            accounts.forEach { account ->
                runCatching {
                    ContentResolver.requestSync(account, CalendarContract.AUTHORITY, extras)
                }
            }
            val startedAt = SystemClock.elapsedRealtime()
            var sawBusy = false
            while (SystemClock.elapsedRealtime() - startedAt < timeoutMs) {
                val busy = accounts.any { account -> isSyncBusy(account) }
                if (busy) {
                    sawBusy = true
                } else if (sawBusy) {
                    return
                } else if (SystemClock.elapsedRealtime() - startedAt >= IdleGraceMs) {
                    // すぐ終わったか、同期が始まらなかった
                    return
                }
                delay(PollIntervalMs)
            }
        } catch (_: SecurityException) {
            // 権限や端末差で同期状態を見れなくても、予定読み自体は続ける
        } catch (_: Exception) {
            // 同期失敗でカレンダー表示を落とさない
        }
    }

    private fun isSyncBusy(account: Account): Boolean {
        return runCatching {
            ContentResolver.isSyncPending(account, CalendarContract.AUTHORITY) ||
                ContentResolver.isSyncActive(account, CalendarContract.AUTHORITY)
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
