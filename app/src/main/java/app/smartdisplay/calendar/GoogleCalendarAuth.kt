package app.smartdisplay.calendar

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/** Google カレンダー読み取り用の認可。 */
object GoogleCalendarAuth {
    const val CalendarReadonlyScope = "https://www.googleapis.com/auth/calendar.readonly"

    private const val PrefsName = "google_calendar_auth"
    private const val KeyLinked = "linked"
    private const val KeyAccount = "account_label"
    private const val AuthorizeTimeoutMs = 20_000L
    private const val TokenCacheTtlMs = 45L * 60L * 1000L
    private const val Tag = "GoogleCalendarAuth"

    @Volatile
    private var cachedAccessToken: String? = null

    @Volatile
    private var cachedAccessTokenAtMs: Long = 0L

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
            clearCachedAccessToken()
        }
    }

    fun cacheAccessToken(accessToken: String) {
        cachedAccessToken = accessToken
        cachedAccessTokenAtMs = SystemClock.elapsedRealtime()
    }

    fun cachedAccessToken(): String? {
        val token = cachedAccessToken?.takeIf { it.isNotBlank() } ?: return null
        val age = SystemClock.elapsedRealtime() - cachedAccessTokenAtMs
        if (age < 0L || age > TokenCacheTtlMs) {
            clearCachedAccessToken()
            return null
        }
        return token
    }

    fun clearCachedAccessToken() {
        cachedAccessToken = null
        cachedAccessTokenAtMs = 0L
    }

    fun authorizationRequest(): AuthorizationRequest {
        return AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(CalendarReadonlyScope)))
            .build()
    }

    /**
     * アクセストークンを返す。まず短いキャッシュ、だめなら認可クライアントへ。
     * UI が必要なときや失敗・タイムアウトは [AuthResult.NeedsUi] / [AuthResult.Failed]。
     */
    suspend fun accessToken(context: Context): AuthResult {
        cachedAccessToken()?.let { return AuthResult.Ready(it) }
        return authorize(context)
    }

    suspend fun authorize(context: Context): AuthResult {
        return withTimeoutOrNull(AuthorizeTimeoutMs) {
            try {
                val client = Identity.getAuthorizationClient(context)
                val result = client.authorize(authorizationRequest()).await()
                if (result.hasResolution()) {
                    val pending = result.pendingIntent ?: return@withTimeoutOrNull AuthResult.Failed
                    AuthResult.NeedsUi(pending)
                } else {
                    val token = result.accessToken?.takeIf { it.isNotBlank() }
                        ?: return@withTimeoutOrNull AuthResult.Failed
                    cacheAccessToken(token)
                    markLinked(context, true, accountLabel(context))
                    AuthResult.Ready(token)
                }
            } catch (error: Exception) {
                Log.w(Tag, "authorize failed", error)
                AuthResult.Failed
            }
        } ?: run {
            Log.w(Tag, "authorize timed out")
            AuthResult.Failed
        }
    }

    fun resultFromIntent(context: Context, data: Intent?): AuthResult {
        return try {
            val client = Identity.getAuthorizationClient(context)
            val result = client.getAuthorizationResultFromIntent(data)
            val token = result.accessToken?.takeIf { it.isNotBlank() }
                ?: return AuthResult.Failed
            cacheAccessToken(token)
            markLinked(context, true, accountLabel(context))
            AuthResult.Ready(token)
        } catch (error: Exception) {
            Log.w(Tag, "resultFromIntent failed", error)
            AuthResult.Failed
        }
    }

    fun clear(context: Context) {
        markLinked(context, false)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
}
