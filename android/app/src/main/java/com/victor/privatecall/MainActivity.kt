package com.victor.privatecall

import android.Manifest
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

class MainActivity : ComponentActivity() {
    private var pipState = mutableStateOf(false)
    private var pendingLink = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingLink.value = intent?.dataString
        setContent {
            PrivateCallTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    App(pipState.value, pendingLink.value) { pendingLink.value = null }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingLink.value = intent.dataString
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (CallSession.inCall && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(9, 16))
                        .build()
                )
            } catch (_: Exception) {
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipState.value = isInPictureInPictureMode
    }
}

private fun ensureEngine(context: Context): CallEngine {
    CallSession.engine?.let { return it }
    val engine = CallEngine(context.applicationContext)
    CallSession.engine = engine
    return engine
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun App(inPip: Boolean, pendingLink: String?, onLinkConsumed: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { SettingsStore(context) }
    val state by CallSession.state.collectAsState()

    // Home is only: server IP:port (remembered) + room number + Join/Create.
    var server by remember { mutableStateOf(settings.lastServer()) }
    var room by remember { mutableStateOf("") }
    var inviteToken by remember { mutableStateOf("") }

    // Invite link prefills server + room + token (fragment or query).
    LaunchedEffect(pendingLink) {
        if (!pendingLink.isNullOrBlank()) {
            val parsed = Signaling.parseLink(pendingLink)
            parsed.server?.let {
                server = Signaling.serverDisplay(it)
                settings.saveServer(server)
            }
            parsed.roomId?.let { room = it }
            parsed.token?.let { inviteToken = it }
            onLinkConsumed()
        }
    }

    // P1-2: never start the mic/camera FGS (or capture) before the runtime
    // permission result is known — on Android 14 that throws SecurityException
    // and crashes. The create/join action is deferred until the dialog returns.
    var pendingCallAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun hasPermission(perm: String) =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingCallAction
        pendingCallAction = null
        if (action != null) {
            if (hasPermission(Manifest.permission.RECORD_AUDIO) ||
                hasPermission(Manifest.permission.CAMERA)
            ) {
                // Proceed with whatever was granted; CallService strips FGS
                // types for ungranted permissions, engine disables capture.
                action()
            } else {
                Toast.makeText(context, "需要麦克风或摄像头权限才能通话", Toast.LENGTH_LONG).show()
            }
        }
    }
    /** Run [action] now if mic/cam already granted, else after the dialog. */
    fun startCallWhenPermitted(action: () -> Unit) {
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
            .filter { !hasPermission(it) }
        if (missing.isEmpty()) {
            if (Build.VERSION.SDK_INT >= 33 &&
                !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
            action()
        } else {
            pendingCallAction = action
            val wanted = missing.toMutableList()
            if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
            permissionLauncher.launch(wanted.toTypedArray())
        }
    }
    fun joinRoom() {
        if (!Signaling.isValidServer(server)) {
            Toast.makeText(context, "填服务器 IP:端口，如 1.2.3.4:8080", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Signaling.isValidRoomId(room)) {
            Toast.makeText(context, "填房间号，或点「创建房间号」", Toast.LENGTH_SHORT).show()
            return
        }
        settings.saveServer(server)
        startCallWhenPermitted {
            CallService.start(context)
            ensureEngine(context).joinRoom(server, room, inviteToken.ifBlank { null })
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            // P1-3 (Android 14): startForegroundService is asynchronous — the
            // FGS upgrade to mediaProjection type must have EXECUTED before
            // ScreenCapturerAndroid calls getMediaProjection(). Wait for the
            // service callback instead of starting capture synchronously.
            // One-time token; system picker already offered single-app share.
            CallService.start(context, CallService.TYPE_ALL) { foreground ->
                if (foreground) {
                    ensureEngine(context).startScreenShare(result.resultCode, data)
                } else {
                    Toast.makeText(context, "前台服务启动失败，无法共享屏幕", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            Toast.makeText(context, "未授权屏幕共享", Toast.LENGTH_SHORT).show()
        }
    }

    if (state.phase == Phase.InCall || state.phase == Phase.Connecting) {
        CallScreen(
            inPip = inPip,
            onToggleMic = { ensureEngine(context).setMic(!state.mic) },
            onToggleCam = { ensureEngine(context).setCam(!state.cam) },
            onToggleScreen = {
                if (state.screen) {
                    ensureEngine(context).stopScreenShare()
                } else {
                    val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                        as MediaProjectionManager
                    projectionLauncher.launch(mpm.createScreenCaptureIntent())
                }
            },
            onHangup = { CallSession.hangup() },
        )
        return
    }

    // ---- Home: server IP:port + room number + Join / Create. Nothing else. ----
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Private Call", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))

        Text("服务器 IP:端口", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(
            value = server,
            onValueChange = {
                server = it
                settings.saveServer(it)
            },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("https://call.example.invalid") },
            shape = SquircleSoft,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next,
            ),
        )

        Text("创建后请复制随机房间号和访问令牌给对方", fontSize = 13.sp)
        Text("生产环境要求 HTTPS/WSS；本地可用 localhost", fontSize = 13.sp)
        OutlinedTextField(
            value = room, onValueChange = { room = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("输入房间号") },
            shape = SquircleSoft,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { joinRoom() }),
        )

        OutlinedTextField(
            value = inviteToken, onValueChange = { inviteToken = it.trim() },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("邀请令牌（加入对方房间时填）") },
            shape = SquircleSoft,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { joinRoom() }),
        )

        Button(
            onClick = { joinRoom() },
            modifier = Modifier.fillMaxWidth().height(60.dp),
            shape = Squircle,
        ) { Text("加入房间", fontSize = 17.sp, fontWeight = FontWeight.Bold) }

        Button(
            onClick = {
                room = Signaling.generateRoomId()
                inviteToken = ""
                joinRoom()
            },
            modifier = Modifier.fillMaxWidth().height(60.dp),
            shape = Squircle,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        ) { Text("创建房间并进入", fontSize = 17.sp, fontWeight = FontWeight.Bold) }

        if (state.status.isNotBlank()) {
            Text(
                state.status,
                color = if (state.phase == Phase.Error) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 14.sp,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CallScreen(
    inPip: Boolean,
    onToggleMic: () -> Unit,
    onToggleCam: () -> Unit,
    onToggleScreen: () -> Unit,
    onHangup: () -> Unit,
) {
    val context = LocalContext.current
    val state by CallSession.state.collectAsState()
    val localTrack by CallSession.localCamTrack.collectAsState()
    val remoteCam by CallSession.remoteCamTrack.collectAsState()
    val remoteScreen by CallSession.remoteScreenTrack.collectAsState()
    val engine = CallSession.engine
    val peer = state.peers.firstOrNull()
    // P3-17: the SFU answer carries dummy slot tracks before anyone joins;
    // only show video once a peer is present and publishing cam/screen,
    // otherwise keep the waiting/avatar state.
    val remoteMain = when {
        peer == null -> null
        peer.screen && remoteScreen != null -> remoteScreen
        peer.cam -> remoteCam
        peer.screen -> remoteScreen
        else -> null
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (engine != null && remoteMain != null) {
            key(engine, remoteMain) {
                VideoRenderer(engine, remoteMain, mirror = false, modifier = Modifier.fillMaxSize())
            }
        } else {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(96.dp)
                        .clip(MaterialShapes.Cookie9Sided.toShape())
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        peer?.name?.take(1) ?: "…",
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontSize = 40.sp, fontWeight = FontWeight.Bold,
                    )
                }
                Text(peer?.name ?: "等待对方加入", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(state.status, color = Color(0xFFB9C4D0), fontSize = 14.sp)
            }
        }

        if (inPip) return@Box

        // Local preview (camera only; screen share not previewed to avoid feedback)
        if (engine != null && localTrack != null && state.cam) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(16.dp)
                    .size(width = 108.dp, height = 144.dp)
                    .clip(Squircle)
                    .background(Color(0xFF1E2630))
            ) {
                key(engine, localTrack) {
                    VideoRenderer(engine, localTrack, mirror = true, modifier = Modifier.fillMaxSize())
                }
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                peer?.let { "${it.name}${if (it.mic) "" else " · 静音"}${if (it.cam) "" else " · 摄像头关"}${if (it.screen) " · 共享中" else ""}" }
                    ?: state.status,
                color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
            )
            if (state.stats.isNotBlank()) {
                Text(state.stats, color = Color(0xFFB9C4D0), fontSize = 12.sp)
            }
            Text(state.relayCandidate, color = if (state.relayCandidate.contains("relay")) Color(0xFF80CBC4) else Color(0xFFFFCC80), fontSize = 12.sp)
            if (state.roomId.isNotBlank() && peer == null) {
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val invite = "Private Call\n房间号：${state.roomId}\n邀请令牌：${state.inviteToken}"
                    cm.setPrimaryClip(ClipData.newPlainText("invite", invite))
                    Toast.makeText(context, "邀请已复制（房间号+令牌）", Toast.LENGTH_SHORT).show()
                }) { Text("房间 ${state.roomId.take(8)}…（点按复制邀请）", color = Color.White) }
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 28.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ControlButton(if (state.mic) "麦克风" else "已静音", state.mic, onToggleMic)
            ControlButton(if (state.cam) "摄像头" else "摄像头关", state.cam, onToggleCam)
            ControlButton(if (state.screen) "停止共享" else "共享屏幕", state.screen, onToggleScreen)
            Button(
                onClick = onHangup,
                modifier = Modifier.size(72.dp),
                shape = MaterialShapes.Cookie9Sided.toShape(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
            ) { Text("挂断", fontSize = 15.sp, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun ControlButton(label: String, active: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.height(56.dp),
        shape = Squircle,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (active) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = if (active) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurface,
        ),
    ) { Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun VideoRenderer(
    engine: CallEngine,
    track: VideoTrack?,
    mirror: Boolean,
    modifier: Modifier = Modifier,
) {
    var renderer by remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceViewRenderer(ctx).apply {
                init(engine.eglBase.eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                setMirror(mirror)
                setEnableHardwareScaler(true)
                renderer = this
            }
        },
    )
    DisposableEffect(track, renderer) {
        val r = renderer
        if (track != null && r != null) track.addSink(r)
        onDispose {
            if (track != null && r != null) {
                try { track.removeSink(r) } catch (_: Exception) {}
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            try { renderer?.release() } catch (_: Exception) {}
        }
    }
}
