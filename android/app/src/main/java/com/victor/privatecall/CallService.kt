package com.victor.privatecall

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service keeping mic/camera/screen alive in background & on lock screen.
 *
 * Review fixes:
 * - P1-2: requested FGS types are intersected with granted runtime permissions
 *   (mic/camera types without the permission throw SecurityException on
 *   Android 14 / targetSdk 34); startForeground is additionally guarded and
 *   degrades to fewer types instead of crashing the process.
 * - P1-3: [start] takes an onForeground callback invoked on the main thread
 *   only AFTER startForeground() has actually executed with the requested
 *   types. MediaProjection creation must wait for that callback; sending the
 *   start intent is not sequencing.
 * - P3-15: START_NOT_STICKY and null/unknown intents stop the service — a
 *   system restart must not resurrect a mic/camera FGS with no active call.
 */
class CallService : Service() {
    companion object {
        const val ACTION_START = "com.victor.privatecall.START"
        const val ACTION_HANGUP = "com.victor.privatecall.HANGUP"
        const val EXTRA_TYPES = "types"
        private const val CHANNEL_ID = "call"
        private const val NOTIF_ID = 1001
        private const val TAG = "PrivateCall"

        const val TYPE_MIC_CAM =
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        const val TYPE_ALL =
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION

        /**
         * Pending "foreground reached" callback, consumed by onStartCommand.
         * Single call at a time, so one slot is enough; a newer start replaces it.
         * Invoked with true once startForeground(types) succeeded, false if the
         * service could not go foreground at all.
         */
        @Volatile
        private var pendingForegroundCallback: ((Boolean) -> Unit)? = null

        fun start(
            context: Context,
            types: Int = TYPE_MIC_CAM,
            onForeground: ((Boolean) -> Unit)? = null,
        ) {
            pendingForegroundCallback = onForeground
            val intent = Intent(context, CallService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TYPES, types)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                // e.g. ForegroundServiceStartNotAllowedException from background.
                Log.e(TAG, "startForegroundService failed", e)
                pendingForegroundCallback = null
                onForeground?.invoke(false)
            }
        }

        fun stop(context: Context) {
            pendingForegroundCallback = null
            try {
                context.stopService(Intent(context, CallService::class.java))
            } catch (_: Exception) {
            }
        }

        /** FGS types that are legal right now given granted permissions (P1-2). */
        fun legalTypes(context: Context, requested: Int): Int = CallLogic.effectiveFgsTypes(
            requested,
            micGranted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED,
            camGranted = ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED,
        )
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HANGUP -> {
                CallSession.hangup()
                stopSelf()
            }
            ACTION_START -> {
                val requested = intent.getIntExtra(EXTRA_TYPES, TYPE_MIC_CAM)
                val types = legalTypes(this, requested)
                val ok = goForeground(types)
                if (ok) {
                    acquireWakeLock()
                } else {
                    // Could not go foreground at all: do not linger as a zombie.
                    stopSelf()
                }
                // P1-3: only now may the caller create a MediaProjection.
                val cb = pendingForegroundCallback
                pendingForegroundCallback = null
                cb?.invoke(ok)
            }
            else -> {
                // P3-15: null intent (sticky restart) or unknown action — no
                // active call owns this start; stop instead of starting a
                // mic/camera FGS from the background.
                Log.w(TAG, "CallService started with no/unknown action, stopping")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * startForeground with permission-legal types; on SecurityException retry
     * dropping camera, then mic, keeping mediaProjection (consent-gated).
     * Returns false only if every attempt failed.
     */
    private fun goForeground(types: Int): Boolean {
        ensureChannel()
        val notif = buildNotification()
        var attempt = types
        while (true) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notif, attempt)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                return true
            } catch (e: Exception) {
                Log.e(TAG, "startForeground(types=$attempt) failed", e)
                attempt = when {
                    attempt and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA != 0 ->
                        attempt and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA.inv()
                    attempt and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0 ->
                        attempt and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv()
                    else -> return false
                }
            }
        }
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PrivateCall:call").apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L) // 4h cap, released on hangup/destroy
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "通话", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "进行中的私密通话"
                        setShowBadge(false)
                    }
                )
            }
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val hangupIntent = PendingIntent.getService(
            this, 1,
            Intent(this, CallService::class.java).apply { action = ACTION_HANGUP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val peerName = CallSession.state.value.peers.firstOrNull()?.name
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_call_outgoing)
            .setContentTitle("Private Call 通话中")
            .setContentText(if (peerName != null) "与 $peerName 通话中" else "等待对方加入…")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.sym_call_missed, "挂断", hangupIntent)
            .build()
    }
}
