package social.endless.echo.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import social.endless.echo.mobile.core.Call
import social.endless.echo.mobile.core.CallPhase

/** Ringing, and where the sound of a call goes. All of it on the main thread. */
internal class CallSound(private val context: Context) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var ringtone: Ringtone? = null
    private var tone: ToneGenerator? = null
    private var focus: AudioFocusRequest? = null
    private var near: PowerManager.WakeLock? = null
    private var talking = false
    private var video = false
    private val speakerState = MutableStateFlow(false)
    val speaker: StateFlow<Boolean> = speakerState

    fun follow(call: Call) {
        if (call.phase == CallPhase.Incoming) ring() else silence()
        val active = call.phase == CallPhase.Outgoing || call.phase == CallPhase.Connecting || call.phase == CallPhase.Active
        if (active && !talking) begin(call.video) else if (!active && talking) end()
        if (call.phase == CallPhase.Outgoing) {
            if (tone == null) tone = try {
                ToneGenerator(AudioManager.STREAM_VOICE_CALL, 60).apply { startTone(ToneGenerator.TONE_SUP_RINGTONE) }
            } catch (_: RuntimeException) {
                null
            }
        } else {
            tone?.release()
            tone = null
        }
    }

    private fun ring() {
        if (ringtone != null || manager.ringerMode == AudioManager.RINGER_MODE_SILENT) return
        if (manager.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            ringtone = RingtoneManager.getRingtone(context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.apply {
                audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
                if (Build.VERSION.SDK_INT >= 28) isLooping = true
                play()
            }
        }
        val rhythm = longArrayOf(0, 800, 1_200)
        context.getSystemService(Vibrator::class.java)?.let {
            if (Build.VERSION.SDK_INT >= 26) it.vibrate(VibrationEffect.createWaveform(rhythm, 0))
            else @Suppress("DEPRECATION") it.vibrate(rhythm, 0)
        }
    }

    private fun silence() {
        ringtone?.stop()
        ringtone = null
        context.getSystemService(Vibrator::class.java)?.cancel()
    }

    private fun begin(withVideo: Boolean) {
        talking = true
        video = withVideo
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= 26) focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()).build()
            .also { manager.requestAudioFocus(it) }
        else @Suppress("DEPRECATION") manager.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        // With a picture the phone is held in front of the face, not at the ear.
        route(withVideo && headset() == null)
    }

    private fun end() {
        talking = false
        near(false)
        if (Build.VERSION.SDK_INT >= 31) manager.clearCommunicationDevice()
        else @Suppress("DEPRECATION") { manager.isSpeakerphoneOn = false }
        manager.mode = AudioManager.MODE_NORMAL
        if (Build.VERSION.SDK_INT >= 26) focus?.let { manager.abandonAudioFocusRequest(it) }
        else @Suppress("DEPRECATION") manager.abandonAudioFocus(null)
        focus = null
        speakerState.value = false
    }

    private fun headset(): AudioDeviceInfo? {
        val kinds = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET) +
            if (Build.VERSION.SDK_INT >= 31) listOf(AudioDeviceInfo.TYPE_BLE_HEADSET) else emptyList()
        val devices = if (Build.VERSION.SDK_INT >= 31) manager.availableCommunicationDevices else manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        return devices.firstOrNull { it.type in kinds }
    }

    fun route(loud: Boolean) {
        if (!talking) return
        if (Build.VERSION.SDK_INT >= 31) {
            val devices = manager.availableCommunicationDevices
            val target = if (loud) devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                else headset() ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            if (target != null) manager.setCommunicationDevice(target)
        } else @Suppress("DEPRECATION") { manager.isSpeakerphoneOn = loud }
        speakerState.value = loud
        near(!loud && !video)
    }

    /** Turns the screen off while the phone is at the ear. */
    private fun near(on: Boolean) {
        val power = context.getSystemService(PowerManager::class.java)
        if (on && near == null && power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            near = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "echo:call").apply { acquire(4 * 3_600_000L) }
        } else if (!on) {
            near?.takeIf { it.isHeld }?.release()
            near = null
        }
    }
}

/** Keeps a call going while another app is open or the screen is off. */
class CallForeground : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching = false
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val calls = echo.calls.value
        if (intent?.action == HANG_UP) {
            calls?.hangUp()
            return START_NOT_STICKY
        }
        val call = calls?.call?.value ?: Call()
        val open = PendingIntent.getActivity(this, 7, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 8, Intent(this, CallForeground::class.java).setAction(HANG_UP), PendingIntent.FLAG_IMMUTABLE)
        val note = Notices.builder(this, Notices.CALLS).setSmallIcon(R.drawable.ic_notice).setContentTitle("Echo call")
            .setContentText("Tap to return to the call").setCategory(Notification.CATEGORY_CALL).setOngoing(true).setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Hang up", stop).build()).build()
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(9, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                if (call.video && RtcLine.granted(this, Manifest.permission.CAMERA)) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
            else startForeground(9, note)
        } catch (_: RuntimeException) {
            // The call goes on, but only while Echo is on screen.
            stopSelf()
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            scope.launch {
                calls?.call?.first { !it.live }
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        getSystemService(NotificationManager::class.java).cancel(9)
        super.onDestroy()
    }

    companion object {
        private const val HANG_UP = "hang-up"
        fun start(context: Context) = try {
            val intent = Intent(context, CallForeground::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        } catch (_: IllegalStateException) {
            null
        }
    }
}
