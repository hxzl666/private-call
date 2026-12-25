package com.victor.privatecall

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.TimeUnit

enum class Phase { Idle, Connecting, InCall, Error }

data class CallUiState(
    val phase: Phase = Phase.Idle,
    val status: String = "",
    val roomId: String = "",
    val inviteToken: String = "",
    val peers: List<PeerInfo> = emptyList(),
    val mic: Boolean = true,
    val cam: Boolean = true,
    val screen: Boolean = false,
    val stats: String = "",
    val iceState: String = "",
    val relayCandidate: String = "--",
)

/**
 * Single-call session singleton so the foreground-service notification (hangup action)
 * and PiP can act on the same call the Activity started.
 */
object CallSession {
    val state = MutableStateFlow(CallUiState())
    val localCamTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteCamTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteScreenTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteAudioTrack = MutableStateFlow<AudioTrack?>(null)
    @Volatile var engine: CallEngine? = null
    val inCall: Boolean get() = state.value.phase == Phase.InCall || state.value.phase == Phase.Connecting

    fun hangup() {
        engine?.hangup()
    }
}

/**
 * WebRTC engine: 3 sendrecv transceivers (mic / camera / screen) to the SFU.
 * Relay-only: iceServers = empty (no STUN/TURN); candidates only go client<->SFU.
 *
 * Review-fix summary (review1):
 * - P1-2 permission guards before capture/FGS paths; setup failures fail the
 *   call cleanly instead of crashing.
 * - P1-4/P2-3 screen transceiver carries a disabled placeholder track (id
 *   "screen0", stream "screen-stream") from the FIRST offer so SSRC/msid are
 *   negotiated; sharing swaps the real track in via sender.setTrack with no
 *   renegotiation, stopping swaps the placeholder back. Camera track id is
 *   "cam0" / stream "cam-stream" so the SFU hint mapping sees cam+screen.
 * - P2-2 re-offer on peer-joined (server contract), queued until the first
 *   answer lands; onRenegotiationNeeded also re-offers when stable.
 * - P2-6 every terminal error path runs cleanup(): PC/WS/factory disposed,
 *   FGS stopped (wake lock released), audio focus abandoned, stats stopped.
 * - P3-11 remote ICE queued until setRemoteDescription succeeds.
 * - P3-12 remote tracks classified by transceiver index (receiver.id match),
 *   audio handled explicitly.
 * - P3-13 codec preferences keep RTX/RED/ULPFEC adjacent to their primary.
 * - P3-14 adaptive screen uses per-interval loss, not cumulative.
 * - P3-18 reconnect with backoff (max 5) on WS loss / ICE failure, recreating
 *   the PeerConnection on the same room; fatal errors (401/404/room-full)
 *   do not retry.
 */
class CallEngine(private val appContext: Context) {
    companion object {
        private const val TAG = "PrivateCall"
        // Screen share ladder
        private const val SCREEN_W0 = 1280
        private const val SCREEN_H0 = 720
        private const val SCREEN_W1 = 1920
        private const val SCREEN_H1 = 1080
        private const val SCREEN_FPS = 30
        private const val SCREEN_BPS0 = 2_000_000
        private const val SCREEN_BPS1 = 4_000_000
        private const val CAM_BPS = 1_500_000
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WS long-lived
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    val eglBase: EglBase = EglBase.create()

    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var ws: WebSocket? = null

    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var camSource: VideoSource? = null
    private var camTrack: VideoTrack? = null
    private var camCapturer: CameraVideoCapturer? = null
    private var camHelper: SurfaceTextureHelper? = null
    private var screenSource: VideoSource? = null
    private var screenTrack: VideoTrack? = null
    private var screenCapturer: ScreenCapturerAndroid? = null
    private var screenHelper: SurfaceTextureHelper? = null
    // P1-4 placeholder: negotiated from the first offer, swapped out on share.
    private var screenPlaceholderSource: VideoSource? = null
    private var screenPlaceholderTrack: VideoTrack? = null

    private var audioTransceiver: RtpTransceiver? = null
    private var camTransceiver: RtpTransceiver? = null
    private var screenTransceiver: RtpTransceiver? = null

    private var statsJob: Job? = null
    private var prevBytesIn = 0L
    private var prevBytesOut = 0L
    private var prevLost = 0L
    private var prevRecv = 0L
    private var prevStatsMs = 0L
    private var goodRounds = 0
    private var screenHiRes = false

    // Signaling / reconnect state (main thread only).
    private var generation = 0 // stale WS/PC callback guard
    @Volatile private var remoteDescSet = false
    @Volatile private var offering = false
    @Volatile private var pendingReoffer = false
    private val pendingIce = mutableListOf<IceCandidate>()
    private var lastWsUrl: String? = null
    private var lastTurn: TurnCredentials? = null
    private var lastServer: String? = null
    private var lastRoom: String? = null
    private var lastToken: String? = null
    private var roomCreator = false
    private var isOfferer = false
    private var joinGeneration = 0
    private var intentionalClose = false
    private var fatalError = false
    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var iceDisconnectJob: Job? = null

    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private fun setState(f: (CallUiState) -> CallUiState) {
        CallSession.state.value = f(CallSession.state.value)
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) ==
            PackageManager.PERMISSION_GRANTED

    // ---------- public API ----------

    /** Create (token=null) or join with the invite token. */
    fun joinRoom(server: String, roomId: String, token: String? = null, reconnect: Boolean = false) {
        beginSession(resetAttempts = !reconnect)
        val joinGen = ++joinGeneration
        val room = roomId.trim()
        val base = try {
            Signaling.normalizeServer(server)
        } catch (e: Exception) {
            failCall(e.message ?: "服务器地址无效")
            return
        }
        lastServer = base
        lastRoom = room
        val name = "Android" // no device-model leak to server/peers
        setState {
            it.copy(
                phase = Phase.Connecting, status = "正在加入房间 $room…",
                peers = emptyList(), roomId = room,
            )
        }
        scope.launch(Dispatchers.IO) {
            try {
                val baseUrl = Signaling.normalizeServer(server)
                val body = Signaling.createRoomBody(room, token ?: if (reconnect) lastToken else null)
                val req = Request.Builder().url("$baseUrl/api/rooms")
                    .post(body.toRequestBody("application/json".toMediaType())).build()
                val call = http.newCall(req)
                call.timeout().timeout(15, TimeUnit.SECONDS)
                val created: RoomCreated
                call.execute().use { resp ->
                    val payload = (resp.body?.string() ?: "").take(4096)
                    if (!resp.isSuccessful) throw IllegalStateException("加入房间失败 HTTP ${resp.code}")
                    created = Signaling.parseRoomCreated(payload)
                    if (created.token.isBlank()) throw IllegalStateException("服务器返回缺少 token")
                }
                val turnReq = Request.Builder().url(Signaling.turnUrl(baseUrl, created.roomId, created.token)).get().build()
                val turnCall = http.newCall(turnReq); turnCall.timeout().timeout(15, TimeUnit.SECONDS)
                val turn: TurnCredentials
                turnCall.execute().use { resp ->
                    val payload = (resp.body?.string() ?: "").take(4096)
                    if (!resp.isSuccessful) throw IllegalStateException("TURN凭证申请失败 HTTP ${resp.code}")
                    turn = Signaling.parseTurnCredentials(payload)
                }
                scope.launch {
                    if (joinGen != joinGeneration || intentionalClose) return@launch
                    lastToken = created.token
                    roomCreator = created.created
                    if (!reconnect) isOfferer = created.created
                    setState { it.copy(roomId = created.roomId, inviteToken = created.token) }
                    joinWs(Signaling.buildWsUrl(baseUrl, created.roomId, created.token, "Android"), turn)
                }
            } catch (e: Exception) {
                Log.e(TAG, "join room failed", e)
                scope.launch { if (joinGen == joinGeneration && !intentionalClose) failCall(e.message ?: "加入房间失败") }
            }
        }
    }

    /** Dispose any previous session's PC/WS before a fresh join (P2-6). */
    private fun beginSession(resetAttempts: Boolean = true) {
        reconnectJob?.cancel(); reconnectJob = null
        intentionalClose = false
        fatalError = false
        if (resetAttempts) reconnectAttempts = 0
        if (pc != null || ws != null || factory != null) {
            // Keep the FGS the Activity just started for this call.
            cleanup(stopService = false)
        }
    }

    fun setMic(on: Boolean) {
        if (on && !granted(Manifest.permission.RECORD_AUDIO)) {
            setState { it.copy(mic = false, status = "未授予麦克风权限") }
            sendState()
            return
        }
        audioTrack?.setEnabled(on)
        setState { it.copy(mic = on) }
        sendState()
    }

    fun setCam(on: Boolean) {
        if (on && !granted(Manifest.permission.CAMERA)) {
            setState { it.copy(cam = false, status = "未授予摄像头权限") }
            sendState()
            return
        }
        camTrack?.setEnabled(on)
        try {
            if (on) camCapturer?.startCapture(1280, 720, 30) else camCapturer?.stopCapture()
        } catch (e: Exception) {
            Log.w(TAG, "cam toggle", e)
        }
        setState { it.copy(cam = on) }
        sendState()
    }

    /**
     * Start screen share. Caller MUST call this from CallService.start's
     * onForeground callback (P1-3): the FGS must already be foreground with
     * the mediaProjection type before ScreenCapturerAndroid calls
     * getMediaProjection() (Android 14). The real track replaces the
     * placeholder negotiated in the first offer (P1-4), so no renegotiation.
     */
    fun startScreenShare(resultCode: Int, data: Intent) {
        val f = factory ?: run {
            setState { it.copy(status = "通话未建立，无法共享屏幕") }
            return
        }
        try {
            stopScreenShareInternal()
            val helper = SurfaceTextureHelper.create("screen", eglBase.eglBaseContext)
            val source = f.createVideoSource(true) // isScreencast: content hint / encoder tuning
            val capturer = ScreenCapturerAndroid(data, object : android.media.projection.MediaProjection.Callback() {
                override fun onStop() {
                    scope.launch { stopScreenShare() }
                }
            })
            capturer.initialize(helper, appContext, source.capturerObserver)
            screenHelper = helper
            screenSource = source
            screenCapturer = capturer
            // id keeps the "screen" hint if a renegotiation ever re-advertises it.
            val track = f.createVideoTrack("screen1", source)
            track.setEnabled(true)
            screenTrack = track
            screenTransceiver?.sender?.setTrack(track, false)
            screenHiRes = false
            goodRounds = 0
            applySenderParams(screenTransceiver?.sender, SCREEN_BPS0, SCREEN_FPS)
            capturer.startCapture(SCREEN_W0, SCREEN_H0, SCREEN_FPS)
            setState { it.copy(screen = true, status = "正在共享屏幕") }
            sendState()
        } catch (e: Exception) {
            // e.g. SecurityException if projection/FGS sequencing still raced.
            Log.e(TAG, "startScreenShare failed", e)
            stopScreenShareInternal()
            setState { it.copy(screen = false, status = "屏幕共享启动失败: ${e.message}") }
            sendState()
        }
    }

    fun stopScreenShare() {
        val wasSharing = CallSession.state.value.screen
        stopScreenShareInternal()
        setState { it.copy(screen = false) }
        sendState()
        if (wasSharing && CallSession.inCall) {
            // Release the mediaProjection FGS type; a later share re-upgrades
            // with a fresh one-time consent token.
            CallService.start(appContext, CallService.TYPE_MIC_CAM)
        }
    }

    private fun stopScreenShareInternal() {
        try { screenCapturer?.stopCapture() } catch (e: Exception) { Log.w(TAG, "screen stop", e) }
        screenCapturer?.dispose()
        screenCapturer = null
        // Swap the placeholder back in (never null) so the negotiated
        // SSRC/msid stays valid for the next share (P1-4).
        try {
            screenTransceiver?.sender?.setTrack(screenPlaceholderTrack, false)
        } catch (e: Exception) {
            Log.w(TAG, "screen placeholder restore", e)
        }
        screenTrack?.dispose()
        screenTrack = null
        screenSource?.dispose()
        screenSource = null
        screenHelper?.dispose()
        screenHelper = null
    }

    fun hangup() {
        joinGeneration++
        intentionalClose = true
        reconnectJob?.cancel(); reconnectJob = null
        try { ws?.send(Signaling.leaveMsg()) } catch (_: Exception) {}
        cleanup(stopService = true)
        setState { CallUiState(status = "已挂断") }
    }

    /**
     * P2-6: terminal failure — dispose PC/WS/factory, stop stats, abandon
     * audio focus and stop the FGS (releases wake lock + notification),
     * then surface the error on the home screen.
     */
    private fun failCall(message: String) {
        intentionalClose = true
        reconnectJob?.cancel(); reconnectJob = null
        cleanup(stopService = true)
        setState {
            it.copy(
                phase = Phase.Error, status = message,
                peers = emptyList(), screen = false, stats = "",
            )
        }
    }

    // ---------- internals ----------

    private fun joinWs(wsUrl: String, turn: TurnCredentials) {
        lastWsUrl = wsUrl
        lastTurn = turn
        val gen = ++generation
        try {
            setupPeerConnection(turn)
        } catch (e: Exception) {
            Log.e(TAG, "setupPeerConnection failed", e)
            failCall("初始化通话失败: ${e.message}")
            return
        }
        setState { it.copy(status = "正在连接信令…") }
        val req = try {
            Request.Builder().url(wsUrl).build()
        } catch (e: Exception) {
            failCall("信令地址无效: ${e.message}")
            return
        }
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (gen != generation) return@launch
                    // Offer rule: the peer already in the room offers when the
                    // other joins (peer-joined); the joiner never offers first.
                    setState { it.copy(status = "信令已连接，等待对方…") }
                    sendState()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch { if (gen == generation) handleServerMsg(text) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "ws failure code=${response?.code}", t)
                scope.launch {
                    if (gen != generation || intentionalClose) return@launch
                    val code = response?.code
                    if (code == 401 || code == 403 || code == 404) {
                        fatalError = true
                        failCall("加入失败（HTTP $code，链接可能已失效）")
                    } else {
                        scheduleReconnectOrFail("信令连接失败: ${t.message}")
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch {
                    if (gen != generation || intentionalClose || fatalError) return@launch
                    if (CallSession.inCall) {
                        scheduleReconnectOrFail("信令已关闭 ($code $reason)")
                    }
                }
            }
        })
    }

    /** P3-18: recreate PC+WS on the same room with backoff, max 5 attempts. */
    private fun scheduleReconnectOrFail(reason: String) {
        if (intentionalClose || fatalError) return
        if (reconnectJob?.isActive == true) return
        val url = lastWsUrl
        val delayMs = CallLogic.reconnectDelayMs(reconnectAttempts + 1)
        if (url == null || delayMs == null) {
            failCall("$reason（重连次数已用完）")
            return
        }
        reconnectAttempts++
        val attempt = reconnectAttempts
        setState {
            it.copy(
                phase = Phase.Connecting,
                status = "连接中断，${delayMs / 1000} 秒后重连（第 $attempt 次）…",
                screen = false,
            )
        }
        // Dispose the dead PC/WS/factory now; keep the FGS (mic/cam types).
        cleanup(stopService = false)
        CallService.start(appContext, CallService.TYPE_MIC_CAM)
        reconnectJob = scope.launch {
            delay(delayMs)
            if (intentionalClose || fatalError) return@launch
            val srv = lastServer
            val room = lastRoom
            if (srv != null && room != null) {
                // Re-POST first: a restarted server (random per-boot secret)
                // rejects the old token; create-or-return recovers the room.
                joinRoom(srv, room, token = null, reconnect = true)
            } else if (lastTurn != null) {
                joinWs(url, lastTurn!!)
            } else {
                failCall("重连失败：缺少 TURN 凭证")
            }
        }
    }

    private fun setupPeerConnection(turn: TurnCredentials) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .createInitializationOptions()
        )
        // Hardware H.264 preferred: DefaultVideoEncoderFactory uses MediaCodec HW
        // encoders; enableH264HighProfile=true. Codec order enforced below.
        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        val audioModule = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        val f = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .setAudioDeviceModule(audioModule)
            .createPeerConnectionFactory()
        factory = f

        requestAudioFocus()

        // P1-2: reflect actual grants; never start capture without permission.
        val micGranted = granted(Manifest.permission.RECORD_AUDIO)
        val camGranted = granted(Manifest.permission.CAMERA)
        if (!micGranted) setState { it.copy(mic = false) }
        if (!camGranted) setState { it.copy(cam = false) }

        val iceServer = PeerConnection.IceServer.builder(turn.urls)
            .setUsername(turn.username).setPassword(turn.credential).createIceServer()
        val config = PeerConnection.RTCConfiguration(listOf(iceServer)).apply {
            iceTransportsType = PeerConnection.IceTransportsType.RELAY
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            keyType = PeerConnection.KeyType.ECDSA
            // Low-latency receiver: fast-accelerate audio jitter buffer, small cap.
            // NACK/PLI remain enabled (default RTCP feedback, never stripped).
            audioJitterBufferFastAccelerate = true
            audioJitterBufferMaxPackets = 20
            enableDscp = true
        }
        val peer = f.createPeerConnection(config, pcObserver)
            ?: throw IllegalStateException("createPeerConnection failed")
        pc = peer

        // Create local media tracks for either role; only the designated
        // offerer creates transceivers. Answerers bind these tracks by remote mid.
        val aSource = f.createAudioSource(MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        })
        audioSource = aSource
        val aTrack = f.createAudioTrack("mic0", aSource)
        aTrack.setEnabled(CallSession.state.value.mic && micGranted)
        audioTrack = aTrack

        setupCamera(f, camGranted)

        val phSource = f.createVideoSource(true)
        val phTrack = f.createVideoTrack("screen0", phSource)
        phTrack.setEnabled(false)
        screenPlaceholderSource = phSource
        screenPlaceholderTrack = phTrack

        if (isOfferer) {
            audioTransceiver = peer.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(
                    RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("audio-stream")
                )
            )
            audioTransceiver?.sender?.setTrack(aTrack, false)
            camTransceiver = peer.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(
                    RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("cam-stream")
                )
            )
            camTransceiver?.sender?.setTrack(camTrack, false)
            applySenderParams(camTransceiver?.sender, CAM_BPS, 30)
            preferH264(camTransceiver)
            screenTransceiver = peer.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(
                    RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("screen-stream")
                )
            )
            screenTransceiver?.sender?.setTrack(phTrack, false)
            applySenderParams(screenTransceiver?.sender, SCREEN_BPS0, SCREEN_FPS)
            preferH264(screenTransceiver)
            videoMids.clear()
            camTransceiver?.mid?.let(videoMids::add)
            screenTransceiver?.mid?.let(videoMids::add)
        }

        CallSession.localCamTrack.value = camTrack
    }

    /**
     * H.264 (HW MediaCodec) first, then VP9/VP8/AV1; each RTX/RED/ULPFEC stays
     * adjacent to its primary codec (P3-13, matched via apt).
     */
    private fun preferH264(transceiver: RtpTransceiver?) {
        val f = factory ?: return
        val t = transceiver ?: return
        try {
            val caps: RtpCapabilities =
                f.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
            val ordered = CallLogic.orderCodecs(caps.codecs) { c ->
                CallLogic.CodecInfo(
                    mimeType = c.mimeType ?: "",
                    preferredPayloadType = c.preferredPayloadType,
                    apt = c.parameters?.get("apt")?.toIntOrNull(),
                )
            }
            if (ordered.isNotEmpty()) {
                val err = t.setCodecPreferences(ordered)
                err?.error()?.let { Log.w(TAG, "setCodecPreferences rejected: ${it.message}") }
            }
            Log.i(TAG, "codec prefs: ${ordered.joinToString { it.mimeType ?: "?" }}")
        } catch (e: Exception) {
            Log.w(TAG, "setCodecPreferences failed", e)
        }
    }

    private fun applySenderParams(sender: RtpSender?, maxBitrateBps: Int, maxFps: Int) {
        val s = sender ?: return
        try {
            val params = s.parameters
            params.degradationPreference =
                org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            params.encodings.forEach { enc ->
                enc.maxBitrateBps = maxBitrateBps
                enc.maxFramerate = maxFps
                enc.scaleResolutionDownBy = 1.0
                // Small-GOP / low-latency is encoder-internal in libwebrtc
                // (MediaCodec realtime); no public GOP knob — keyframe on PLI.
            }
            s.parameters = params
        } catch (e: Exception) {
            Log.w(TAG, "sender params", e)
        }
    }

    private fun setupCamera(f: PeerConnectionFactory, camGranted: Boolean) {
        val source = f.createVideoSource(false)
        camSource = source
        if (camGranted) {
            val enumerator = Camera2Enumerator(appContext)
            val deviceName = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
                ?: enumerator.deviceNames.firstOrNull()
            if (deviceName != null) {
                val capturer = enumerator.createCapturer(deviceName, null)
                val helper = SurfaceTextureHelper.create("cam", eglBase.eglBaseContext)
                capturer.initialize(helper, appContext, source.capturerObserver)
                camCapturer = capturer
                camHelper = helper
                if (CallSession.state.value.cam) {
                    try { capturer.startCapture(1280, 720, 30) } catch (e: Exception) {
                        Log.w(TAG, "cam start", e)
                    }
                }
            }
        }
        // Track exists (negotiated SSRC) even without permission/camera;
        // it simply produces no frames until capture runs.
        val track = f.createVideoTrack("cam0", source)
        track.setEnabled(CallSession.state.value.cam && camGranted)
        camTrack = track
    }

    private fun bindOfferTransceivers(peer: PeerConnection, mlines: List<CallLogic.OfferMline>) {
        for (line in mlines) {
            val mid = line.mid ?: continue
            val transceiver = peer.transceivers.firstOrNull { it.mid == mid } ?: continue
            val slot = when (line.kind) {
                "audio" -> 0
                "video" -> line.videoIndex + 1
                else -> -1
            }
            val track = when (slot) {
                0 -> audioTrack
                1 -> camTrack
                2 -> screenPlaceholderTrack
                else -> null
            } ?: continue
            val ok = transceiver.sender.setTrack(track, false)
            if (!ok) Log.w(TAG, "bind remote mid $mid failed")
            when (slot) {
                0 -> audioTransceiver = transceiver
                1 -> {
                    videoMids.add(mid)
                    camTransceiver = transceiver
                    applySenderParams(transceiver.sender, CAM_BPS, 30)
                    preferH264(transceiver)
                }
                2 -> {
                    videoMids.add(mid)
                    screenTransceiver = transceiver
                    applySenderParams(transceiver.sender, SCREEN_BPS0, SCREEN_FPS)
                    preferH264(transceiver)
                }
            }
        }
    }

    private fun createOffer(renegotiation: Boolean) {
        if (!isOfferer) return
        val peer = pc ?: return
        if (offering) {
            pendingReoffer = true
            return
        }
        if (renegotiation &&
            peer.signalingState() != PeerConnection.SignalingState.STABLE
        ) {
            pendingReoffer = true
            return
        }
        offering = true
        peer.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                val localSdp = CallLogic.filterRelayCandidates(desc.description)
                peer.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        offering = false
                        val sent = try {
                            ws?.send(Signaling.offerMsg(localSdp)) ?: false
                        } catch (_: Exception) { false }
                        if (!sent) {
                            scheduleReconnectOrFail("信令发送失败")
                            return
                        }
                        if (!renegotiation) {
                            setState { it.copy(phase = Phase.InCall, status = "等待对方加入…") }
                            startStatsLoop()
                        }
                        sendState()
                    }
                    override fun onSetFailure(error: String) {
                        offering = false
                        scope.launch { failCall("setLocalDescription 失败: $error") }
                    }
                    override fun onCreateSuccess(d: SessionDescription) {}
                    override fun onCreateFailure(error: String) {}
                }, SessionDescription(SessionDescription.Type.OFFER, localSdp))
            }
            override fun onCreateFailure(error: String) {
                offering = false
                scope.launch { failCall("createOffer 失败: $error") }
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String) {}
        }, MediaConstraints())
    }

    /** P2-2: existing peer re-offers when a peer joins (server contract). */
    private fun maybeReoffer() {
        if (pc == null || ws == null) {
            pendingReoffer = true
            return
        }
        createOffer(renegotiation = true)
    }

    private fun handleServerMsg(text: String) {
        val msg = try {
            Signaling.parseServerMsg(text)
        } catch (e: Exception) {
            Log.w(TAG, "bad signaling msg (${text.length} chars)", e)
            return
        }
        when (msg) {
            is ServerMsg.Offer -> {
                val peer = pc ?: return
                val offerSdp = CallLogic.filterRelayCandidates(msg.sdp)
                peer.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        val sections = CallLogic.parseOfferMlines(offerSdp)
                        bindOfferTransceivers(peer, sections)
                        scope.launch {
                            remoteDescSet = true
                            val queued = pendingIce.toList()
                            pendingIce.clear()
                            queued.forEach { pc?.addIceCandidate(it) }
                        }
                        peer.createAnswer(object : SdpObserver {
                            override fun onCreateSuccess(desc: SessionDescription) {
                                val localSdp = CallLogic.filterRelayCandidates(desc.description)
                                peer.setLocalDescription(object : SdpObserver {
                                    override fun onSetSuccess() {
                                        ws?.send(Signaling.answerMsg(localSdp))
                                    }
                                    override fun onSetFailure(error: String) { failCall("setLocalDescription 失败: $error") }
                                    override fun onCreateSuccess(d: SessionDescription) {}
                                    override fun onCreateFailure(error: String) {}
                                }, SessionDescription(SessionDescription.Type.ANSWER, localSdp))
                            }
                            override fun onCreateFailure(error: String) { failCall("createAnswer 失败: $error") }
                            override fun onSetSuccess() {}
                            override fun onSetFailure(error: String) {}
                        }, MediaConstraints())
                    }
                    override fun onSetFailure(error: String) { failCall("setRemoteDescription 失败: $error") }
                    override fun onCreateSuccess(d: SessionDescription) {}
                    override fun onCreateFailure(error: String) {}
                }, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
            }
            is ServerMsg.Answer -> {
                val answerSdp = CallLogic.filterRelayCandidates(msg.sdp)
                pc?.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        scope.launch {
                            remoteDescSet = true
                            // P3-11: flush ICE that arrived before the answer.
                            val queued = pendingIce.toList()
                            pendingIce.clear()
                            queued.forEach { pc?.addIceCandidate(it) }
                            setState { it.copy(status = "已连接") }
                            if (pendingReoffer) {
                                pendingReoffer = false
                                createOffer(renegotiation = true)
                            }
                        }
                    }
                    override fun onSetFailure(error: String) {
                        scope.launch { failCall("setRemoteDescription 失败: $error") }
                    }
                    override fun onCreateSuccess(d: SessionDescription) {}
                    override fun onCreateFailure(error: String) {}
                }, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
            }
            is ServerMsg.Ice -> {
                // Relay-only both ways: drop non-relay remote candidates.
                if (!msg.ice.candidate.contains(" typ relay")) return
                val candidate =
                    IceCandidate(msg.ice.sdpMid, msg.ice.sdpMLineIndex, msg.ice.candidate)
                // P3-11: libwebrtc rejects candidates before remote description.
                if (remoteDescSet) pc?.addIceCandidate(candidate) else if (pendingIce.size < 64) pendingIce += candidate
            }
            is ServerMsg.Peers -> setState { it.copy(peers = msg.peers) }
            is ServerMsg.PeerJoined -> {
                setState { st ->
                    st.copy(
                        peers = (st.peers.filter { it.id != msg.peer.id } + msg.peer),
                        status = "${msg.peer.name} 已加入",
                    )
                }
                sendState()
                if (isOfferer) maybeReoffer()
            }
            is ServerMsg.PeerLeft -> {
                setState { st ->
                    st.copy(peers = st.peers.filter { it.id != msg.peerId }, status = "对方已离开")
                }
                // Remote slots now carry SFU dummy tracks again; the UI keys
                // off peers.isEmpty() for the waiting state (P3-17).
            }
            is ServerMsg.Error -> {
                if (msg.fatal || msg.message.contains("room full")) {
                    fatalError = true
                    failCall("服务器错误: ${msg.message}")
                } else {
                    // Non-fatal (bad json / unknown type): surface, keep call.
                    setState { it.copy(status = "服务器提示: ${msg.message}") }
                }
            }
            is ServerMsg.Unknown -> Log.i(TAG, "unknown signaling type ${msg.type}")
        }
    }

    private fun sendState() {
        val st = CallSession.state.value
        try { ws?.send(Signaling.stateMsg(st.mic, st.cam, st.screen)) } catch (_: Exception) {}
    }

    private val pcObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            if (!candidate.sdp.contains(" typ relay")) return
            try {
                ws?.send(Signaling.iceMsg(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex))
            } catch (_: Exception) {
            }
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            scope.launch {
                setState { it.copy(iceState = state.name) }
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        reconnectAttempts = 0
                        iceDisconnectJob?.cancel(); iceDisconnectJob = null
                        val connected = CallLogic.shouldEnterInCall(true)
                        setState {
                            it.copy(
                                phase = if (connected) Phase.InCall else it.phase,
                                status = "通话中",
                            )
                        }
                        startStatsLoop()
                    }
                    PeerConnection.IceConnectionState.FAILED ->
                        scheduleReconnectOrFail("ICE 失败（中继不可达？检查服务器 UDP 端口）")
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        setState { it.copy(status = "连接中断，等待恢复…") }
                        iceDisconnectJob?.cancel()
                        iceDisconnectJob = scope.launch {
                            delay(5_000)
                            if (CallSession.state.value.iceState ==
                                PeerConnection.IceConnectionState.DISCONNECTED.name
                            ) {
                                scheduleReconnectOrFail("ICE 长时间断开")
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                scope.launch {
                    setState {
                        it.copy(
                            phase = if (CallLogic.shouldEnterInCall(true)) Phase.InCall else it.phase,
                            status = "通话中",
                        )
                    }
                    reconnectAttempts = 0
                    startStatsLoop()
                }
            }
        }
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {
            // P1-4: placeholder swap should not need this, but if libwebrtc
            // asks (e.g. track change), re-offer instead of ignoring it.
            scope.launch {
                if (remoteDescSet && isOfferer && CallSession.state.value.phase == Phase.InCall) {
                    maybeReoffer()
                }
            }
        }
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            val track = receiver.track() ?: return
            // P3-12: match by receiver.id() against our fixed transceiver
            // order (wrapper objects are not reference-equal), mid as fallback.
            val transceivers = pc?.transceivers ?: emptyList()
            var index = transceivers.indexOfFirst { it.receiver?.id() == receiver.id() }
            if (index < 0) {
                // Fallback: SFU track-id hints (screen/cam substrings).
                val tid = track.id()?.lowercase() ?: ""
                index = when {
                    "screen" in tid -> 2
                    "cam" in tid -> 1
                    else -> -1
                }
            }
            val slot = CallLogic.classifyRemote(index, track.kind() ?: "")
            scope.launch {
                when (slot) {
                    CallLogic.RemoteSlot.AUDIO -> {
                        (track as? AudioTrack)?.let {
                            it.setEnabled(true)
                            CallSession.remoteAudioTrack.value = it
                        }
                    }
                    CallLogic.RemoteSlot.CAMERA ->
                        (track as? VideoTrack)?.let {
                            it.setEnabled(true)
                            CallSession.remoteCamTrack.value = it
                        }
                    CallLogic.RemoteSlot.SCREEN ->
                        (track as? VideoTrack)?.let {
                            it.setEnabled(true)
                            CallSession.remoteScreenTrack.value = it
                        }
                    CallLogic.RemoteSlot.UNKNOWN -> {
                        // Last resort: first free video slot.
                        (track as? VideoTrack)?.let {
                            it.setEnabled(true)
                            if (CallSession.remoteCamTrack.value == null)
                                CallSession.remoteCamTrack.value = it
                            else CallSession.remoteScreenTrack.value = it
                        }
                    }
                }
            }
        }
        override fun onRemoveTrack(receiver: RtpReceiver) {
            val track = receiver.track()
            scope.launch {
                if (CallSession.remoteCamTrack.value == track) CallSession.remoteCamTrack.value = null
                if (CallSession.remoteScreenTrack.value == track) CallSession.remoteScreenTrack.value = null
                if (CallSession.remoteAudioTrack.value == track) CallSession.remoteAudioTrack.value = null
            }
        }
    }

    // ---------- stats + adaptive screen ----------

    private fun startStatsLoop() {
        statsJob?.cancel()
        prevBytesIn = 0; prevBytesOut = 0; prevLost = 0; prevRecv = 0; prevStatsMs = 0
        statsJob = scope.launch {
            while (true) {
                delay(1000)
                val peer = pc ?: break
                peer.getStats { report ->
                    var rttMs: Double? = null
                    var jitterMs: Double? = null
                    var lost = 0L
                    var recv = 0L
                    var bytesIn = 0L
                    var bytesOut = 0L
                    var availOut: Double? = null
                    var codec = ""
                    for (s in report.statsMap.values) {
                        val m = s.members
                        fun num(k: String): Double? = (m[k] as? Number)?.toDouble()
                        when (s.type) {
                            "candidate-pair" -> {
                                if (m["state"] == "succeeded" || m["nominated"] == true) {
                                    num("currentRoundTripTime")?.let { rttMs = it * 1000 }
                                    val selected = m["selectedCandidatePairId"] as? String
                                    selected?.let { id -> report.statsMap[id]?.let { pair ->
                                        val localId = pair.members["localCandidateId"] as? String
                                        val remoteId = pair.members["remoteCandidateId"] as? String
                                        val localType = localId?.let { report.statsMap[it]?.members?.get("candidateType") as? String }
                                        val remoteType = remoteId?.let { report.statsMap[it]?.members?.get("candidateType") as? String }
                                        setState { st -> st.copy(relayCandidate = "${localType ?: "?"} ↔ ${remoteType ?: "?"}") }
                                    } }
                                    availOut = num("availableOutgoingBitrate")
                                }
                            }
                            "inbound-rtp" -> {
                                num("jitter")?.let { j ->
                                    jitterMs = maxOf(jitterMs ?: 0.0, j * 1000)
                                }
                                lost += num("packetsLost")?.toLong() ?: 0
                                recv += num("packetsReceived")?.toLong() ?: 0
                                bytesIn += num("bytesReceived")?.toLong() ?: 0
                            }
                            "outbound-rtp" -> {
                                bytesOut += num("bytesSent")?.toLong() ?: 0
                            }
                            "codec" -> {
                                (m["mimeType"] as? String)?.let {
                                    if (it.startsWith("video/") && codec.isEmpty()) codec = it
                                }
                            }
                        }
                    }
                    val now = System.currentTimeMillis()
                    var inKbps = 0L
                    var outKbps = 0L
                    if (prevStatsMs > 0 && now > prevStatsMs) {
                        val dt = (now - prevStatsMs) / 1000.0
                        inKbps = (((bytesIn - prevBytesIn) * 8) / dt / 1000).toLong().coerceAtLeast(0)
                        outKbps = (((bytesOut - prevBytesOut) * 8) / dt / 1000).toLong().coerceAtLeast(0)
                    }
                    // P3-14: interval loss since previous sample.
                    val lossPct = CallLogic.intervalLossPct(prevLost, prevRecv, lost, recv)
                    prevBytesIn = bytesIn; prevBytesOut = bytesOut
                    prevLost = lost; prevRecv = recv; prevStatsMs = now
                    val text = buildString {
                        append("RTT ${rttMs?.toInt()?.toString() ?: "--"}ms")
                        append(" · jitter ${jitterMs?.toInt()?.toString() ?: "--"}ms")
                        append(" · 丢包 ${"%.1f".format(lossPct)}%")
                        append("\n下行 ${inKbps}kbps · 上行 ${outKbps}kbps")
                        if (codec.isNotEmpty()) append(" · $codec")
                        append(" · ICE ${CallSession.state.value.iceState}")
                    }
                    scope.launch {
                        setState { it.copy(stats = text) }
                        adaptScreen(lossPct, availOut, outKbps)
                    }
                }
            }
        }
    }

    /** 720p30@2M start; up to 1080p@4M after sustained headroom; drop back on loss. */
    private fun adaptScreen(lossPct: Double, availOutBps: Double?, outKbps: Long) {
        if (!CallSession.state.value.screen) return
        val capturer = screenCapturer ?: return
        if (lossPct > 5.0) {
            goodRounds = 0
            if (screenHiRes) {
                screenHiRes = false
                try { capturer.changeCaptureFormat(SCREEN_W0, SCREEN_H0, SCREEN_FPS) } catch (_: Exception) {}
                applySenderParams(screenTransceiver?.sender, SCREEN_BPS0, SCREEN_FPS)
                Log.i(TAG, "screen adapt down to 720p (interval loss $lossPct%)")
            }
            return
        }
        val headroom = (availOutBps ?: 0.0) > SCREEN_BPS1 * 1.3 || outKbps > 1800
        if (!screenHiRes && lossPct < 1.0 && headroom) {
            if (++goodRounds >= 5) {
                screenHiRes = true
                goodRounds = 0
                try { capturer.changeCaptureFormat(SCREEN_W1, SCREEN_H1, SCREEN_FPS) } catch (_: Exception) {}
                applySenderParams(screenTransceiver?.sender, SCREEN_BPS1, SCREEN_FPS)
                Log.i(TAG, "screen adapt up to 1080p")
            }
        } else if (!headroom) {
            goodRounds = 0
        }
    }

    // ---------- audio focus / cleanup ----------

    private fun requestAudioFocus() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener { }
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            )
        }
    }

    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
        focusRequest = null
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = false
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    /**
     * Dispose everything session-scoped. Idempotent. [stopService] also stops
     * the FGS (releasing wake lock/notification); reconnect keeps it running.
     */
    private fun cleanup(stopService: Boolean) {
        generation++ // invalidate callbacks from the old WS/PC
        statsJob?.cancel()
        statsJob = null
        iceDisconnectJob?.cancel(); iceDisconnectJob = null
        stopScreenShareInternal()
        try { camCapturer?.stopCapture() } catch (_: Exception) {}
        camCapturer?.dispose(); camCapturer = null
        camHelper?.dispose(); camHelper = null
        CallSession.localCamTrack.value = null
        CallSession.remoteCamTrack.value = null
        CallSession.remoteScreenTrack.value = null
        CallSession.remoteAudioTrack.value = null
        camTrack?.dispose(); camTrack = null
        camSource?.dispose(); camSource = null
        audioTrack?.dispose(); audioTrack = null
        audioSource?.dispose(); audioSource = null
        screenPlaceholderTrack?.dispose(); screenPlaceholderTrack = null
        screenPlaceholderSource?.dispose(); screenPlaceholderSource = null
        audioTransceiver = null; camTransceiver = null; screenTransceiver = null
        pc?.close(); pc?.dispose(); pc = null
        try { ws?.close(1000, "leave") } catch (_: Exception) {}
        ws = null
        factory?.dispose(); factory = null
        remoteDescSet = false
        offering = false
        pendingReoffer = false
        pendingIce.clear()
        abandonAudioFocus()
        if (stopService) CallService.stop(appContext)
    }
}
