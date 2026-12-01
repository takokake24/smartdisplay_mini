package app.smartdisplay.jihou

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

private const val PrefsName = "jihou_settings"
private const val KeyEnabled = "enabled"
private const val KeyWifiEnabled = "wifi_enabled"
private const val KeyBluetoothEnabled = "bluetooth_enabled"
private const val KeyAwayEnabled = "away_enabled"

class JihouSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)

    var wifiEnabled by mutableStateOf(loadFlag(KeyWifiEnabled, defaultWhenMissing = true))
        private set

    var bluetoothEnabled by mutableStateOf(loadFlag(KeyBluetoothEnabled, defaultWhenMissing = true))
        private set

    var awayEnabled by mutableStateOf(loadFlag(KeyAwayEnabled, defaultWhenMissing = false))
        private set

    /** いずれかの状況で時報を鳴らす設定があるか。 */
    val anyEnabled: Boolean
        get() = wifiEnabled || bluetoothEnabled || awayEnabled

    fun updateWifiEnabled(value: Boolean) {
        if (wifiEnabled == value) {
            return
        }
        wifiEnabled = value
        prefs.edit().putBoolean(KeyWifiEnabled, value).apply()
    }

    fun updateBluetoothEnabled(value: Boolean) {
        if (bluetoothEnabled == value) {
            return
        }
        bluetoothEnabled = value
        prefs.edit().putBoolean(KeyBluetoothEnabled, value).apply()
    }

    fun updateAwayEnabled(value: Boolean) {
        if (awayEnabled == value) {
            return
        }
        awayEnabled = value
        prefs.edit().putBoolean(KeyAwayEnabled, value).apply()
    }

    /**
     * Wi-Fi と Bluetooth が両方つながっているときは Wi-Fi 接続時の設定を優先する。
     * どちらもつながっていないときは外出中の設定を使う。
     */
    fun allowsChime(wifiConnected: Boolean, bluetoothConnected: Boolean): Boolean {
        return when {
            wifiConnected -> wifiEnabled
            bluetoothConnected -> bluetoothEnabled
            else -> awayEnabled
        }
    }

    fun summaryLabel(): String {
        if (!anyEnabled) {
            return "オフ"
        }
        val parts = buildList {
            if (wifiEnabled) add("Wi-Fi接続時")
            if (bluetoothEnabled) add("Bluetooth接続時")
            if (awayEnabled) add("外出中")
        }
        return parts.joinToString("・")
    }

    /**
     * 旧「時報 ON/OFF」からの移行。
     * 旧オフ → すべてオフ。旧オン／未設定 → Wi-Fi・Bluetooth オン、外出中オフ。
     */
    private fun loadFlag(key: String, defaultWhenMissing: Boolean): Boolean {
        if (prefs.contains(key)) {
            return prefs.getBoolean(key, defaultWhenMissing)
        }
        if (prefs.contains(KeyEnabled)) {
            val legacyEnabled = prefs.getBoolean(KeyEnabled, true)
            return if (key == KeyAwayEnabled) {
                false
            } else {
                legacyEnabled
            }
        }
        return defaultWhenMissing
    }
}

@Composable
fun rememberJihouSettings(): JihouSettings {
    val context = LocalContext.current
    return remember { JihouSettings(context.applicationContext) }
}
