package app.smartdisplay.calendar

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import app.smartdisplay.util.NetworkLog
import app.smartdisplay.util.NetworkLogCategory
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Google カレンダー読み取り用の認可。 */
object GoogleCalendarAuth {
    const val CalendarReadonlyScope = "https://www.googleapis.com/auth/calendar.readonly"

    private const val PrefsName = "google_calendar_auth"
    private const val KeyLinked = "linked"
    private const val KeyAccount = "account_label"
    private const val KeyAccessToken = "access_token"
    private const val KeyAccessTokenAt = "access_token_at_ms"
    private const val AuthorizeTimeoutSeconds = 15L
    private const val TokenCacheTtlMs = 50L * 60L * 1000L
    private const val Tag = "GoogleCalendarAuth"
    private const val AuthDestination = "googleapis.com/calendar/auth"

    @Volatile
    private var memoryToken: String? = null

    @Volatile
    private var memoryTokenAtElapsedMs: Long = 0L

    sealed class AuthResult {
        data class Ready(val accessToken: String) : AuthResult()
        data class NeedsUi(val pendingIntent: PendingIntent) : AuthResult()
        data object Failed : AuthResult()
    }

    fun isLinked(context: Context): Boolean {
        return prefs(context).getBoolean(KeyLinked, false)
    }

    fun accountLabel(context: Context): String? {
        return prefs(context).getString(KeyAccount, null)?.takeIf { it.isNotBlank() }
    }

    fun markLinked(context: Context, linked: Boolean, accountLabel: String? = null) {
        prefs(context).edit()
            .putBoolean(KeyLinked, linked)
            .putString(KeyAccount, if (linked) accountLabel.orEmpty() else null)
            .apply()
        if (!linked) {
            clearAccessToken(context)
        }
    }

    fun cacheAccessToken(context: Context, accessToken: String) {
        memoryToken = accessToken
        memoryTokenAtElapsedMs = SystemClock.elapsedRealtime()
        prefs(context).edit()
            .putString(KeyAccessToken, accessToken)
            .putLong(KeyAccessTokenAt, System.currentTimeMillis())
            .apply()
    }

    fun clearAccessToken(context: Context) {
        memoryToken = null
        memoryTokenAtElapsedMs = 0L
        prefs(context).edit()
            .remove(KeyAccessToken)
            .remove(KeyAccessTokenAt)
            .apply()
    }

    fun authorizationRequest(): AuthorizationRequest {
        return AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(CalendarReadonlyScope)))
            .filterByAuthorizedAccounts(false)
            .build()
    }

    suspend fun accessToken(context: Context): AuthResult {
        val app = context.applicationContext
        storedAccessToken(app)?.let { token ->
            Log.i(Tag, "using stored access token")
            return AuthResult.Ready(token)
        }
        Log.i(Tag, "no stored token; trying silent authorize")
        return authorize(app, recordLog = true)
    }

    suspend fun authorize(
        context: Context,
        recordLog: Boolean = false,
    ): AuthResult {
        val app = context.applicationContext
        return withContext(Dispatchers.IO) {
            try {
                val client = Identity.getAuthorizationClient(app)
                val result = Tasks.await(
                    client.authorize(authorizationRequest()),
                    AuthorizeTimeoutSeconds,
                    TimeUnit.SECONDS,
                )
                if (result.hasResolution()) {
                    val pending = result.pendingIntent
                    if (pending == null) {
                        if (recordLog) {
                            NetworkLog.record(
                                NetworkLogCategory.Calendar,
                                AuthDestination,
                                "失敗（UI なし）",
                            )
                        }
                        AuthResult.Failed
                    } else {
                        if (recordLog) {
                            NetworkLog.record(
                                NetworkLogCategory.Calendar,
                                AuthDestination,
                                "要ログイン",
                            )
                        }
                        AuthResult.NeedsUi(pending)
                    }
                } else {
                    val token = result.accessToken?.takeIf { it.isNotBlank() }
                    if (token == null) {
                        if (recordLog) {
                            NetworkLog.record(
                                NetworkLogCategory.Calendar,
                                AuthDestination,
                                "失敗（トークンなし）",
                            )
                        }
                        AuthResult.Failed
                    } else {
                        cacheAccessToken(app, token)
                        markLinked(app, true, accountLabel(app))
                        if (recordLog) {
                            NetworkLog.record(
                                NetworkLogCategory.Calendar,
                                AuthDestination,
                                "成功",
                            )
                        }
                        AuthResult.Ready(token)
                    }
                }
            } catch (_: TimeoutException) {
                Log.w(Tag, "authorize timed out")
                if (recordLog) {
                    NetworkLog.record(
                        NetworkLogCategory.Calendar,
                        AuthDestination,
                        "失敗（タイムアウト）",
                    )
                }
                AuthResult.Failed
            } catch (error: Exception) {
                Log.w(Tag, "authorize failed", error)
                if (recordLog) {
                    val detail = error.message?.takeIf { it.isNotBlank() }
                        ?: error.javaClass.simpleName
                    NetworkLog.record(
                        NetworkLogCategory.Calendar,
                        AuthDestination,
                        "失敗（$detail）",
                    )
                }
                AuthResult.Failed
            }
        }
    }

    fun resultFromIntent(context: Context, data: Intent?): AuthResult {
        val app = context.applicationContext
        return try {
            val client = Identity.getAuthorizationClient(app)
            val result = client.getAuthorizationResultFromIntent(data)
            val token = result.accessToken?.takeIf { it.isNotBlank() }
            if (token == null) {
                NetworkLog.record(
                    NetworkLogCategory.Calendar,
                    AuthDestination,
                    "失敗（ログイン結果にトークンなし）",
                )
                AuthResult.Failed
            } else {
                cacheAccessToken(app, token)
                markLinked(app, true, accountLabel(app))
                NetworkLog.record(
                    NetworkLogCategory.Calendar,
                    AuthDestination,
                    "成功（ログイン）",
                )
                AuthResult.Ready(token)
            }
        } catch (error: Exception) {
            Log.w(Tag, "resultFromIntent failed", error)
            val detail = error.message?.takeIf { it.isNotBlank() }
                ?: error.javaClass.simpleName
            NetworkLog.record(
                NetworkLogCategory.Calendar,
                AuthDestination,
                "失敗（$detail）",
            )
            AuthResult.Failed
        }
    }

    fun clear(context: Context) {
        markLinked(context.applicationContext, false)
    }

    private fun storedAccessToken(context: Context): String? {
        val memory = memoryToken?.takeIf { it.isNotBlank() }
        if (memory != null) {
            val age = SystemClock.elapsedRealtime() - memoryTokenAtElapsedMs
            if (age in 0L until TokenCacheTtlMs) {
                return memory
            }
        }
        val prefs = prefs(context)
        val token = prefs.getString(KeyAccessToken, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val at = prefs.getLong(KeyAccessTokenAt, 0L)
        val age = System.currentTimeMillis() - at
        if (at <= 0L || age < 0L || age > TokenCacheTtlMs) {
            clearAccessToken(context)
            return null
        }
        memoryToken = token
        memoryTokenAtElapsedMs = SystemClock.elapsedRealtime()
        return token
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
}
