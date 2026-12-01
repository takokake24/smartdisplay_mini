package app.smartdisplay

import android.app.Application
import android.content.Context
import app.smartdisplay.audio.AudioPrioritySettings
import app.smartdisplay.audio.EffectPlayer
import app.smartdisplay.audio.LocalPlaybackDucker
import app.smartdisplay.audio.PriorityAudioMonitor
import app.smartdisplay.audio.SoundPresenceGate
import app.smartdisplay.battery.BatteryAnnounceSettings
import app.smartdisplay.battery.BatteryAnnouncer
import app.smartdisplay.jihou.HourlyChimeController
import app.smartdisplay.jihou.JihouSettings
import app.smartdisplay.notification.DeviceNotificationAnnouncer
import app.smartdisplay.notification.NotificationAnnounceSettings
import app.smartdisplay.notification.NotificationCenter
import app.smartdisplay.speech.AnnouncementGate
import app.smartdisplay.speech.SpeechSpeaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

/**
 * mini固有: 時報・通知読み上げを Activity 表示中以外でも動かすための共有ランタイム。
 * 常駐通知の表示切替と、「外出中も鳴らす」「終了」もここ経由で扱う。
 */
class KeepAliveRuntime(private val app: Application) {
    private val lock = Any()
    private var started = false
    private var exiting = false
    private var notificationVisible = false
    private var lastKeepAlivePresentation: String? = null

    lateinit var presenceGate: SoundPresenceGate
        private set
    lateinit var effects: EffectPlayer
        private set
    lateinit var speechSpeaker: SpeechSpeaker
        private set
    lateinit var announcementGate: AnnouncementGate
        private set
    lateinit var jihouSettings: JihouSettings
        private set
    lateinit var audioPrioritySettings: AudioPrioritySettings
        private set
    lateinit var notificationAnnounceSettings: NotificationAnnounceSettings
        private set
    lateinit var batteryAnnounceSettings: BatteryAnnounceSettings
        private set
    lateinit var chimeController: HourlyChimeController
        private set
    lateinit var notifications: NotificationCenter
        private set
    lateinit var priorityAudioMonitor: PriorityAudioMonitor
        private set

    private lateinit var playbackDucker: LocalPlaybackDucker
    private lateinit var deviceAnnouncer: DeviceNotificationAnnouncer
    private lateinit var batteryAnnouncer: BatteryAnnouncer
    private val duckScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var duckJob: Job? = null

    fun ensureStarted(): KeepAliveRuntime {
        synchronized(lock) {
            if (exiting || started) {
                return this
            }
            presenceGate = SoundPresenceGate(app)
            effects = EffectPlayer(app)
            effects.presenceGate = presenceGate
            playbackDucker = LocalPlaybackDucker(app)
            announcementGate = AnnouncementGate()
            speechSpeaker = SpeechSpeaker(app)
            jihouSettings = JihouSettings(app)
            audioPrioritySettings = AudioPrioritySettings(app)
            priorityAudioMonitor = PriorityAudioMonitor(app, audioPrioritySettings)
            audioPrioritySettings.onPackagesChanged = {
                priorityAudioMonitor.refresh()
            }
            // 優先アプリ再生中は他再生をダックしない（ナビ音声などを下げない）
            duckJob = duckScope.launch {
                combine(
                    announcementGate.speechActive,
                    announcementGate.chimeSequenceActive,
                    priorityAudioMonitor.active,
                ) { speaking, chime, priority ->
                    (speaking || chime) && !priority
                }.collect { duckOthers ->
                    playbackDucker.setDucked(duckOthers)
                }
            }
            notificationAnnounceSettings = NotificationAnnounceSettings(app)
            batteryAnnounceSettings = BatteryAnnounceSettings(app)
            chimeController = HourlyChimeController(
                context = app,
                speaker = speechSpeaker,
                announcementGate = announcementGate,
                presenceGate = presenceGate,
                jihouSettings = jihouSettings,
                priorityAudioActive = priorityAudioMonitor.active,
                initiallyEnabled = jihouSettings.anyEnabled,
            )
            notifications = NotificationCenter(
                speaker = speechSpeaker,
                effects = effects,
                announcementGate = announcementGate,
                presenceGate = presenceGate,
                priorityAudioActive = priorityAudioMonitor.active,
            )
            deviceAnnouncer = DeviceNotificationAnnouncer(
                context = app,
                notifications = notifications,
                settings = notificationAnnounceSettings,
            )
            batteryAnnouncer = BatteryAnnouncer(
                context = app,
                notifications = notifications,
                settings = batteryAnnounceSettings,
                isResident = { notificationVisible && !exiting },
            )
            presenceGate.setOnRecomputed {
                refreshKeepAliveNotificationIfChanged()
            }
            presenceGate.addOnAudibleRevoked {
                silenceAudible()
            }
            presenceGate.start()
            priorityAudioMonitor.start()
            chimeController.start()
            deviceAnnouncer.start()
            batteryAnnouncer.start()
            started = true
        }
        return this
    }

    /** Bluetooth切断や外出抑制で、再生中の読み上げ・SE・時報をすぐ止める。 */
    private fun silenceAudible() {
        if (exiting) {
            return
        }
        runCatching { speechSpeaker.stop() }
        runCatching { effects.stop() }
        runCatching { chimeController.interruptAudible() }
    }

    fun shouldShowNotification(): Boolean = notificationVisible && !exiting

    /**
     * 常駐通知用の「いま鳴る状態」。
     * 時報は接続状況ごとの設定、通知は読み上げ設定かつ外出抑制でないとき。
     */
    fun keepAliveAudibleState(): KeepAliveAudibleState {
        ensureStarted()
        val jihouActive = jihouSettings.allowsChime(
            wifiConnected = presenceGate.wifiConnectedNow(),
            bluetoothConnected = presenceGate.bluetoothAudioConnectedNow(),
        )
        val notificationActive =
            notificationAnnounceSettings.speechEnabled && presenceGate.mayPlay
        return KeepAliveAudibleState(
            jihouActive = jihouActive,
            notificationActive = notificationActive,
            mayPlay = presenceGate.mayPlay,
        )
    }

    private fun refreshKeepAliveNotificationIfChanged() {
        if (!notificationVisible || exiting || !started) {
            return
        }
        val state = keepAliveAudibleState()
        val presentation = state.presentationKey()
        if (presentation == lastKeepAlivePresentation) {
            return
        }
        lastKeepAlivePresentation = presentation
        KeepAliveService.refresh(app, state.mayPlay)
    }

    fun onAppForeground() {
        if (exiting) {
            return
        }
        notificationVisible = false
        lastKeepAlivePresentation = null
        KeepAliveService.hide(app)
    }

    fun onAppBackground() {
        if (exiting) {
            return
        }
        ensureStarted()
        notificationVisible = true
        val state = keepAliveAudibleState()
        lastKeepAlivePresentation = state.presentationKey()
        KeepAliveService.show(app, state.mayPlay)
    }

    fun enableAwaySound() {
        if (exiting) {
            return
        }
        ensureStarted()
        presenceGate.setAwaySoundEnabled(true)
    }

    fun exitApp() {
        synchronized(lock) {
            if (exiting) {
                return
            }
            exiting = true
        }
        notificationVisible = false
        release()
        exitProcess(0)
    }

    private fun release() {
        synchronized(lock) {
            if (!started) {
                return
            }
            started = false
            duckJob?.cancel()
            duckJob = null
            duckScope.cancel()
            runCatching { batteryAnnouncer.stop() }
            runCatching { deviceAnnouncer.stop() }
            runCatching { chimeController.release() }
            runCatching { notifications.release() }
            runCatching { speechSpeaker.release() }
            runCatching { effects.release() }
            runCatching { priorityAudioMonitor.release() }
            audioPrioritySettings.onPackagesChanged = null
            runCatching { presenceGate.release() }
            runCatching { playbackDucker.setDucked(false) }
        }
    }

    companion object {
        fun from(context: Context): KeepAliveRuntime {
            return (context.applicationContext as SmartDisplayApp).keepAlive
        }
    }
}

/** 常駐通知に出す、時報／通知の現在の鳴動可否。 */
data class KeepAliveAudibleState(
    val jihouActive: Boolean,
    val notificationActive: Boolean,
    val mayPlay: Boolean,
) {
    fun presentationKey(): String =
        "${jihouActive}:${notificationActive}:${mayPlay}"
}
