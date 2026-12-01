package app.smartdisplay.calendar

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch

/**
 * Google カレンダー連携の開始。
 * 成功時に [onLinked]（アクセストークン付き）を呼ぶ。
 */
@Composable
fun rememberGoogleCalendarLinker(
    onLinked: (accessToken: String) -> Unit,
    onFailed: () -> Unit = {},
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            onFailed()
            return@rememberLauncherForActivityResult
        }
        when (val auth = GoogleCalendarAuth.resultFromIntent(context, result.data)) {
            is GoogleCalendarAuth.AuthResult.Ready -> onLinked(auth.accessToken)
            else -> onFailed()
        }
    }
    return {
        scope.launch {
            when (val auth = GoogleCalendarAuth.authorize(context, recordLog = true)) {
                is GoogleCalendarAuth.AuthResult.Ready -> onLinked(auth.accessToken)
                is GoogleCalendarAuth.AuthResult.NeedsUi -> {
                    runCatching {
                        launcher.launch(
                            IntentSenderRequest.Builder(auth.pendingIntent).build(),
                        )
                    }.onFailure { onFailed() }
                }
                GoogleCalendarAuth.AuthResult.Failed -> onFailed()
            }
        }
    }
}
