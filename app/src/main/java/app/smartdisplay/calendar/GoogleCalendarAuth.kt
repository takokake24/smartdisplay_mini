package app.smartdisplay.calendar

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.tasks.await

/** Google カレンダー読み取り用の認可。 */
object GoogleCalendarAuth {
    const val CalendarReadonlyScope = "https://www.googleapis.com/auth/calendar.readonly"

    private const val PrefsName = "google_calendar_auth"
    private const val KeyLinked = "linked"
    private const val KeyAccount = "account_label"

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
    }

    fun authorizationRequest(): AuthorizationRequest {
        return AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(CalendarReadonlyScope)))
            .build()
    }

    suspend fun authorize(context: Context): AuthResult {
        return try {
            val client = Identity.getAuthorizationClient(context.applicationContext)
            val result = client.authorize(authorizationRequest()).await()
            if (result.hasResolution()) {
                val pending = result.pendingIntent ?: return AuthResult.Failed
                AuthResult.NeedsUi(pending)
            } else {
                val token = result.accessToken?.takeIf { it.isNotBlank() }
                    ?: return AuthResult.Failed
                markLinked(context, true, accountLabel(context))
                AuthResult.Ready(token)
            }
        } catch (_: Exception) {
            AuthResult.Failed
        }
    }

    fun resultFromIntent(context: Context, data: Intent?): AuthResult {
        return try {
            val client = Identity.getAuthorizationClient(context.applicationContext)
            val result = client.getAuthorizationResultFromIntent(data)
            val token = result.accessToken?.takeIf { it.isNotBlank() }
                ?: return AuthResult.Failed
            markLinked(context, true, accountLabel(context))
            AuthResult.Ready(token)
        } catch (_: Exception) {
            AuthResult.Failed
        }
    }

    fun clear(context: Context) {
        markLinked(context, false)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
}
