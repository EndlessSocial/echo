package social.endless.echo.mobile

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import social.endless.echo.mobile.core.Call
import social.endless.echo.mobile.core.CallEnd
import social.endless.echo.mobile.core.CallPhase
import social.endless.echo.mobile.core.CallRecord
import social.endless.echo.mobile.core.Calls

/** Asks for the microphone, and the camera when needed, right before they are used. */
@Composable
internal fun rememberCallPermission(onReady: (video: Boolean) -> Unit): (Boolean) -> Unit {
    val context = LocalContext.current
    var video by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (RtcLine.granted(context, Manifest.permission.RECORD_AUDIO)) onReady(video)
        else Toast.makeText(context, "Echo needs the microphone for calls. Allow it in the system’s app settings.", Toast.LENGTH_LONG).show()
    }
    return { wanted ->
        video = wanted
        val missing = listOfNotNull(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA.takeIf { wanted }).filterNot { RtcLine.granted(context, it) }
        // The way back to a running call is a notification, so this is the moment to ask for those too.
        if (missing.isEmpty()) onReady(wanted) else ask.launch((missing + listOfNotNull(
            Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 && !Notices.allowed(context) })).toTypedArray())
    }
}

internal fun callEndText(call: Call): String = when (call.end) {
    CallEnd.Declined -> if (call.outgoing) "Declined" else "You declined"
    CallEnd.Busy -> "Busy in another call"
    CallEnd.NoAnswer -> if (call.outgoing) "No answer. They can only be called while Echo is open." else "Missed call"
    CallEnd.Cancelled -> "Cancelled"
    CallEnd.Failed -> "Couldn’t connect. One of the networks may block calls."
    CallEnd.Unavailable -> "Couldn’t reach the relay"
    CallEnd.Permission -> "The microphone couldn’t be used"
    CallEnd.Disconnected -> "The connection was lost"
    else -> "Call ended"
}

internal fun clockText(seconds: Long): String =
    if (seconds < 3600) "%d:%02d".format(seconds / 60, seconds % 60) else "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)

internal fun callRecordText(record: CallRecord): String {
    val kind = if (record.video) "video call" else "call"
    return when (record.kind) {
        "completed" -> (if (record.outgoing) "Outgoing $kind" else "Incoming $kind") + " · " + clockText(record.seconds)
        "missed" -> if (record.outgoing) "No answer to your $kind" else "Missed $kind"
        "declined" -> if (record.outgoing) "Your $kind was declined" else "You declined a $kind"
        else -> kind.replaceFirstChar(Char::uppercase) + " couldn’t connect"
    }
}

/** Covers the app while there is a call. */
@Composable
internal fun CallScreen(calls: Calls, call: Call, title: String) {
    val sound = LocalContext.current.echo.callSound
    val line by calls.line.collectAsState()
    val rtc = line as? RtcLine
    val speaker by sound.speaker.collectAsState()
    var answering by remember { mutableStateOf("") }
    val answer = rememberCallPermission { calls.accept(answering) }
    val view = LocalView.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    DisposableEffect(Unit) {
        // Somebody may be typing when the phone rings, and the keyboard would cover the buttons.
        focus.clearFocus()
        keyboard?.hide()
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    // Leaving the screen by accident must not end the call. Home and the notification work as usual.
    BackHandler {}
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(call.phase) { while (call.phase == CallPhase.Active) { now = System.currentTimeMillis(); delay(500) } }

    Box(Modifier.fillMaxSize().background(Color(0xFF0B0D0B)).clickable(enabled = false) {}) {
        val remote = rtc?.remoteVideo?.collectAsState()?.value
        val local = rtc?.localVideo?.collectAsState()?.value
        val front = rtc?.frontCamera?.collectAsState()?.value ?: true
        val showRemote = remote != null && call.phase == CallPhase.Active
        if (showRemote) Picture(remote, mirrored = false, above = false, Modifier.fillMaxSize())
        // Keeps the name and the buttons readable on a bright picture.
        if (showRemote) listOf(Alignment.TopCenter to listOf(Color(0xB3000000), Color.Transparent), Alignment.BottomCenter to listOf(Color.Transparent, Color(0xB3000000)))
            .forEach { (edge, shade) -> Box(Modifier.align(edge).fillMaxWidth().height(170.dp).background(Brush.verticalGradient(shade))) }
        if (local != null && !call.cameraOff) Picture(local, mirrored = front, above = true,
            Modifier.align(Alignment.TopEnd).systemBarsPadding().padding(12.dp).size(108.dp, 160.dp).clip(RoundedCornerShape(12.dp)))
        Column(Modifier.align(if (showRemote) Alignment.TopStart else Alignment.Center).systemBarsPadding()
            .padding(start = 24.dp, top = 20.dp, end = if (local != null) 130.dp else 24.dp),
            horizontalAlignment = if (showRemote) Alignment.Start else Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!showRemote) ChatAvatar(title)
            Text(title, color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(when (call.phase) {
                CallPhase.Outgoing -> "Calling…"
                CallPhase.Incoming -> if (call.video) "Video call" else "Voice call"
                CallPhase.Connecting -> "Connecting…"
                CallPhase.Active -> clockText((now - call.startedAt).coerceAtLeast(0) / 1000)
                else -> callEndText(call)
            }, Modifier.semantics { if (call.phase != CallPhase.Active) liveRegion = LiveRegionMode.Polite }, color = Color(0xFFD5DDD5), textAlign = TextAlign.Center)
            if (call.phase == CallPhase.Incoming || call.phase == CallPhase.Outgoing) Text("Encrypted between the two devices. A direct connection shows each side the other’s network address.",
                color = Color(0xFF9AA59A), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
        }
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().systemBarsPadding().padding(bottom = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally)) {
            when {
                call.phase == CallPhase.Incoming -> {
                    CallButton("Decline", HANDSET, Color(0xFFD93636), Color.White) { calls.hangUp() }
                    CallButton("Answer", HANDSET, Color(0xFF3DFF7A), Color.Black) { answering = call.id; answer(call.video) }
                }
                call.live -> {
                    fun tint(on: Boolean) = if (on) Color.White to Color.Black else Color(0xFF2A312A) to Color.White
                    tint(call.muted).let { CallButton(if (call.muted) "Unmute" else "Mute", MIC, it.first, it.second) { calls.mute() } }
                    if (call.video && (local != null)) {
                        tint(call.cameraOff).let { CallButton(if (call.cameraOff) "Camera on" else "Camera off", CAMERA, it.first, it.second) { calls.camera() } }
                        CallButton("Flip", "M4 12a8 8 0 0 1 14-5l2-2v6h-6 M20 12a8 8 0 0 1-14 5l-2 2v-6h6", Color(0xFF2A312A), Color.White) { rtc.turnCamera() }
                    }
                    tint(speaker).let { CallButton("Speaker", "M4 9v6h4l5 4V5L8 9z M16 9a4 4 0 0 1 0 6 M18.5 6.5a8 8 0 0 1 0 11", it.first, it.second) { sound.route(!speaker) } }
                    CallButton("Hang up", HANDSET, Color(0xFFD93636), Color.White) { calls.hangUp() }
                }
            }
        }
    }
}

@Composable
private fun CallButton(label: String, path: String, color: Color, content: Color, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(60.dp).clip(CircleShape).background(color).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
            contentAlignment = Alignment.Center) { EchoLineIcon(path, content, 26.dp) }
        Text(label, Modifier.clearAndSetSemantics {}, color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

@Composable
private fun Picture(track: VideoTrack, mirrored: Boolean, above: Boolean, modifier: Modifier) {
    var shown by remember { mutableStateOf<VideoTrack?>(null) }
    fun SurfaceViewRenderer.detach() {
        // The call may have ended and taken its pictures with it.
        try { shown?.removeSink(this) } catch (_: IllegalStateException) { }
        shown = null
    }
    AndroidView(factory = { context ->
        SurfaceViewRenderer(context).apply {
            init(RtcLine.egl.eglBaseContext, null)
            setScalingType(if (above) RendererCommon.ScalingType.SCALE_ASPECT_FILL else RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            setZOrderMediaOverlay(above)
            setEnableHardwareScaler(true)
        }
    }, modifier, onRelease = { it.detach(); it.release() }, update = { renderer ->
        renderer.setMirror(mirrored)
        if (shown !== track) {
            renderer.detach()
            try {
                track.addSink(renderer)
                shown = track
            } catch (_: IllegalStateException) { }
        }
    })
}

internal const val HANDSET = "M5 4h4l2 5-2.5 1.5a11 11 0 0 0 5 5L15 13l5 2v4a1 1 0 0 1-1 1A16 16 0 0 1 4 5a1 1 0 0 1 1-1z"
internal const val CAMERA = "M3 7h12v10H3z M15 11l6-3v8l-6-3z"
private const val MIC = "M9 5a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0z M5 11a7 7 0 0 0 14 0 M12 18v3"
