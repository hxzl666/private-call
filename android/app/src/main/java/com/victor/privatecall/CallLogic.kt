package com.victor.privatecall

/**
 * Pure, Android-free decision logic extracted from CallEngine/CallService so the
 * review-fix behaviour is unit-testable on the JVM.
 */
object CallLogic {

    // ServiceInfo.FOREGROUND_SERVICE_TYPE_* values (kept as literals: pure JVM).
    const val FGS_MEDIA_PROJECTION = 32 // 1 shl 5
    const val FGS_CAMERA = 64 // 1 shl 6
    const val FGS_MICROPHONE = 128 // 1 shl 7

    /**
     * P1-2: a microphone/camera FGS type may only be requested while the matching
     * runtime permission is granted, otherwise startForeground() throws
     * SecurityException on Android 14 (targetSdk 34). Strip ungranted types.
     * mediaProjection is gated by the one-time projection consent, not a runtime
     * permission, so it passes through.
     */
    fun effectiveFgsTypes(requested: Int, micGranted: Boolean, camGranted: Boolean): Int {
        var t = requested
        if (!micGranted) t = t and FGS_MICROPHONE.inv()
        if (!camGranted) t = t and FGS_CAMERA.inv()
        return t
    }

    /** P3-13: minimal view of RtpCapabilities.CodecCapability for ordering. */
    data class CodecInfo(
        val mimeType: String,
        val preferredPayloadType: Int,
        val apt: Int?, // parameters["apt"] for RTX: payload type of its primary
    )

    private fun primaryRank(mime: String): Int = when (mime.lowercase()) {
        "video/h264" -> 0
        "video/vp9" -> 1
        "video/vp8" -> 2
        "video/av1" -> 3
        else -> 4
    }

    private fun isCompanion(mime: String): Boolean =
        mime.lowercase() in setOf("video/rtx", "video/red", "video/ulpfec")

    /**
     * Order codecs H264 > VP9 > VP8 > AV1, keeping each companion codec
     * (RTX/RED/ULPFEC) immediately after the primary it belongs to (matched by
     * RTX apt == primary preferredPayloadType). Companions without a matching
     * primary keep their relative order at the end. Stable within a rank.
     */
    fun <T> orderCodecs(codecs: List<T>, info: (T) -> CodecInfo): List<T> {
        val primaries = codecs.filter { !isCompanion(info(it).mimeType) }
            .sortedBy { primaryRank(info(it).mimeType) } // stable sort
        val companions = codecs.filter { isCompanion(info(it).mimeType) }.toMutableList()
        val out = mutableListOf<T>()
        for (p in primaries) {
            out += p
            val pt = info(p).preferredPayloadType
            val mine = companions.filter { info(it).apt == pt }
            out += mine
            companions.removeAll(mine)
        }
        out += companions
        return out
    }

    /**
     * P3-14: loss percentage over the interval since the previous sample, not
     * cumulative since call start. Counter resets (new PC / SSRC) yield 0.
     */
    fun intervalLossPct(prevLost: Long, prevRecv: Long, lost: Long, recv: Long): Double {
        val dLost = lost - prevLost
        val dRecv = recv - prevRecv
        if (dLost < 0 || dRecv < 0) return 0.0
        val total = dLost + dRecv
        return if (total > 0) dLost * 100.0 / total else 0.0
    }

    enum class RemoteSlot { AUDIO, CAMERA, SCREEN, UNKNOWN }

    /**
     * P3-12: classify a remote track by its transceiver index in our fixed
     * offer order (0=mic, 1=camera, 2=screen); kind is only a sanity check.
     */
    fun classifyRemote(transceiverIndex: Int, kind: String): RemoteSlot = when {
        kind == "audio" -> RemoteSlot.AUDIO
        transceiverIndex == 1 -> RemoteSlot.CAMERA
        transceiverIndex == 2 -> RemoteSlot.SCREEN
        transceiverIndex == 0 -> RemoteSlot.AUDIO
        else -> RemoteSlot.UNKNOWN
    }

    /** Parse offer sections retaining their mids and offerer-assigned slot order. */
    data class OfferMline(val mid: String?, val kind: String, val videoIndex: Int)

    fun parseOfferMlines(sdp: String): List<OfferMline> {
        var videoIndex = 0
        var current: OfferMline? = null
        val result = mutableListOf<OfferMline>()
        for (line in sdp.lineSequence()) {
            if (line.startsWith("m=")) {
                val kind = line.drop(2).substringBefore(' ')
                current = OfferMline(null, kind, if (kind == "video") videoIndex++ else -1)
                result += current
            } else if (current != null && line.startsWith("a=mid:")) {
                current = current.copy(mid = line.substringAfter(':').trim())
                result[result.lastIndex] = current
            }
        }
        return result
    }

    fun shouldEnterInCall(connected: Boolean): Boolean = connected

    fun filterRelayCandidates(sdp: String): String = sdp.lineSequence()
        .filter { !it.startsWith("a=candidate:") || Regex("\\btyp relay(?:\\s|$)", RegexOption.IGNORE_CASE).containsMatchIn(it) }
        .joinToString("\r\n")

    /** Reconnect backoff (P3-18): 1s,2s,4s,8s,15s cap; null = give up. */
    fun reconnectDelayMs(attempt: Int, maxAttempts: Int = 5): Long? {
        if (attempt < 1 || attempt > maxAttempts) return null
        return minOf(15_000L, 1000L shl (attempt - 1))
    }
}
