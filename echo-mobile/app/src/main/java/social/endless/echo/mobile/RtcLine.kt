package social.endless.echo.mobile

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import social.endless.echo.mobile.core.CallLine
import social.endless.echo.mobile.core.text
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Microphone, camera and the encrypted connection of one call. */
internal class RtcLine(private val context: Context, private val video: Boolean, private val events: CallLine.Events) : CallLine {
    private val factory = factory(context)
    private val audioSource: AudioSource
    private val audio: AudioTrack
    private var capturer: CameraVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var texture: SurfaceTextureHelper? = null
    private var connection: PeerConnection? = null
    private var closed = false
    private val local = MutableStateFlow<VideoTrack?>(null)
    private val remote = MutableStateFlow<VideoTrack?>(null)
    val localVideo: StateFlow<VideoTrack?> = local
    val remoteVideo: StateFlow<VideoTrack?> = remote
    private val front = MutableStateFlow(true)
    val frontCamera: StateFlow<Boolean> = front

    init {
        if (!granted(context, Manifest.permission.RECORD_AUDIO)) throw IOException("No microphone")
        audioSource = factory.createAudioSource(MediaConstraints())
        audio = factory.createAudioTrack("audio", audioSource)
        if (video && granted(context, Manifest.permission.CAMERA)) openCamera()
    }

    /** A call goes on without a picture when there is no camera or another app uses it. */
    private fun openCamera() {
        val cameras = Camera2Enumerator(context)
        val name = cameras.deviceNames.firstOrNull(cameras::isFrontFacing) ?: cameras.deviceNames.firstOrNull() ?: return
        front.value = cameras.isFrontFacing(name)
        val camera = cameras.createCapturer(name, null) ?: return
        val source = factory.createVideoSource(false)
        val helper = SurfaceTextureHelper.create("camera", egl.eglBaseContext)
        camera.initialize(helper, context, source.capturerObserver)
        camera.startCapture(1280, 720, 30)
        capturer = camera
        videoSource = source
        texture = helper
        local.value = factory.createVideoTrack("video", source)
    }

    override suspend fun connect(servers: List<Map<String, Any?>>) {
        val config = PeerConnection.RTCConfiguration(servers.map { server ->
            val urls = (server["urls"] as? List<*>).orEmpty().filterIsInstance<String>()
            PeerConnection.IceServer.builder(urls).setUsername(server.text("username")).setPassword(server.text("credential")).createIceServer()
        }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            // Finds a new way when the phone moves from Wi-Fi to mobile data.
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val next = factory.createPeerConnection(config, Watcher()) ?: throw IOException("No connection")
        connection = next
        next.addTrack(audio, listOf("echo"))
        local.value?.let { next.addTrack(it, listOf("echo")) }
    }

    override suspend fun offer(): String {
        val line = current()
        // Without a camera here, the other picture is still welcome.
        if (video && local.value == null) line.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
        val made = describe { line.createOffer(it, MediaConstraints()) }
        apply { line.setLocalDescription(it, made) }
        return made.description
    }

    override suspend fun answer(offer: String): String {
        val line = current()
        apply { line.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, offer)) }
        val made = describe { line.createAnswer(it, MediaConstraints()) }
        apply { line.setLocalDescription(it, made) }
        return made.description
    }

    override suspend fun answered(answer: String) {
        val line = current()
        apply { line.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
    }

    private fun current() = connection?.takeUnless { closed } ?: throw IOException("Closed")

    override suspend fun ice(candidate: Map<String, Any?>) {
        val text = candidate.text("candidate")
        // An empty one says that there are no more.
        if (text.isEmpty() || closed) return
        connection?.addIceCandidate(IceCandidate(candidate.text("sdpMid"), (candidate["sdpMLineIndex"] as? Long)?.toInt() ?: 0, text))
    }

    override fun mute(muted: Boolean) { if (!closed) audio.setEnabled(!muted) }

    override fun camera(off: Boolean) {
        if (closed) return
        local.value?.setEnabled(!off)
        // Also turns off the light next to the camera.
        try {
            if (off) capturer?.stopCapture() else capturer?.startCapture(1280, 720, 30)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun turnCamera() {
        if (!closed) capturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFront: Boolean) { front.value = isFront }
            override fun onCameraSwitchError(error: String?) = Unit
        })
    }

    override fun close() {
        if (closed) return
        closed = true
        val picture = local.value
        // Views let go of the pictures first.
        local.value = null
        remote.value = null
        try {
            capturer?.stopCapture()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        connection?.dispose()
        connection = null
        capturer?.dispose()
        picture?.dispose()
        videoSource?.dispose()
        texture?.dispose()
        audio.dispose()
        audioSource.dispose()
    }

    private suspend fun describe(start: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { waiting ->
        start(object : SdpObserver {
            override fun onCreateSuccess(made: SessionDescription) { if (waiting.isActive) waiting.resume(made) }
            override fun onCreateFailure(error: String?) { if (waiting.isActive) waiting.resumeWithException(IOException(error)) }
            override fun onSetSuccess() = Unit
            override fun onSetFailure(error: String?) = Unit
        })
    }

    private suspend fun apply(start: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { waiting ->
        start(object : SdpObserver {
            override fun onSetSuccess() { if (waiting.isActive) waiting.resume(Unit) }
            override fun onSetFailure(error: String?) { if (waiting.isActive) waiting.resumeWithException(IOException(error)) }
            override fun onCreateSuccess(made: SessionDescription?) = Unit
            override fun onCreateFailure(error: String?) = Unit
        })
    }

    private inner class Watcher : PeerConnection.Observer {
        override fun onIceCandidate(found: IceCandidate) =
            events.candidate(mapOf("candidate" to found.sdp, "sdpMid" to found.sdpMid, "sdpMLineIndex" to found.sdpMLineIndex.toLong()))
        override fun onIceConnectionChange(now: PeerConnection.IceConnectionState) {
            when (now) {
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> events.connected()
                PeerConnection.IceConnectionState.FAILED -> events.failed()
                PeerConnection.IceConnectionState.DISCONNECTED -> events.interrupted()
                else -> Unit
            }
        }
        override fun onTrack(transceiver: RtpTransceiver) { (transceiver.receiver.track() as? VideoTrack)?.let { if (!closed) remote.value = it } }
        override fun onSignalingChange(now: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(now: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidatesRemoved(gone: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
    }

    companion object {
        /** Shared by the camera, the codecs and the views that show the pictures. */
        val egl: EglBase by lazy { EglBase.create() }
        private var shared: PeerConnectionFactory? = null

        fun granted(context: Context, permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

        // The library is large, so it is loaded with the first call and not when the app starts.
        @Synchronized
        private fun factory(context: Context): PeerConnectionFactory = shared ?: run {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
            PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory().also { shared = it }
        }
    }
}
