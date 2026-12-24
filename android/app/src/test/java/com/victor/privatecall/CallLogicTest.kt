package com.victor.privatecall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Review1 fix logic: P1-2 FGS types, P3-12 classification, P3-13 codec
 *  adjacency, P3-14 interval loss, P3-18 reconnect backoff. */
class CallLogicTest {

    @Test fun fgsTypesStripUngranted() {
        val all = CallLogic.FGS_MICROPHONE or CallLogic.FGS_CAMERA or
            CallLogic.FGS_MEDIA_PROJECTION
        assertEquals(all, CallLogic.effectiveFgsTypes(all, micGranted = true, camGranted = true))
        // Mic denied: microphone type must go (Android 14 SecurityException),
        // mediaProjection (consent-gated) stays.
        assertEquals(
            CallLogic.FGS_CAMERA or CallLogic.FGS_MEDIA_PROJECTION,
            CallLogic.effectiveFgsTypes(all, micGranted = false, camGranted = true),
        )
        assertEquals(
            CallLogic.FGS_MEDIA_PROJECTION,
            CallLogic.effectiveFgsTypes(all, micGranted = false, camGranted = false),
        )
        assertEquals(
            0,
            CallLogic.effectiveFgsTypes(
                CallLogic.FGS_MICROPHONE or CallLogic.FGS_CAMERA,
                micGranted = false, camGranted = false,
            ),
        )
    }

    @Test fun codecOrderKeepsRtxAdjacentToPrimary() {
        fun c(mime: String, pt: Int, apt: Int? = null) =
            CallLogic.CodecInfo(mime, pt, apt)
        // Deliberately scrambled, RTX/RED detached like libwebrtc defaults.
        val input = listOf(
            c("video/VP8", 96), c("video/rtx", 97, apt = 96),
            c("video/H264", 102), c("video/red", 116),
            c("video/VP9", 98), c("video/rtx", 99, apt = 98),
            c("video/rtx", 103, apt = 102), c("video/AV1", 104),
            c("video/ulpfec", 117),
        )
        val ordered = CallLogic.orderCodecs(input) { it }
        assertEquals(
            listOf(
                "video/H264", "video/rtx", // apt=102 follows H264
                "video/VP9", "video/rtx", // apt=98
                "video/VP8", "video/rtx", // apt=96
                "video/AV1",
                "video/red", "video/ulpfec", // unmatched companions last, stable
            ),
            ordered.map { it.mimeType },
        )
        assertEquals(listOf(102, 103, 98, 99, 96, 97, 104, 116, 117),
            ordered.map { it.preferredPayloadType })
    }

    @Test fun intervalLossNotCumulative() {
        // Early burst: 50 lost of 100. Later clean interval must read 0%,
        // where cumulative would still show ~33%.
        assertEquals(50.0, CallLogic.intervalLossPct(0, 0, 50, 50), 0.001)
        assertEquals(0.0, CallLogic.intervalLossPct(50, 50, 50, 150), 0.001)
        // Late loss is visible immediately.
        assertEquals(10.0, CallLogic.intervalLossPct(50, 150, 60, 240), 0.001)
        // Counter reset (new PC) -> 0, no negative garbage.
        assertEquals(0.0, CallLogic.intervalLossPct(60, 240, 0, 10), 0.001)
        assertEquals(0.0, CallLogic.intervalLossPct(0, 0, 0, 0), 0.001)
    }

    @Test fun classifyRemoteByTransceiverIndex() {
        assertEquals(CallLogic.RemoteSlot.AUDIO, CallLogic.classifyRemote(0, "audio"))
        assertEquals(CallLogic.RemoteSlot.CAMERA, CallLogic.classifyRemote(1, "video"))
        assertEquals(CallLogic.RemoteSlot.SCREEN, CallLogic.classifyRemote(2, "video"))
        assertEquals(CallLogic.RemoteSlot.AUDIO, CallLogic.classifyRemote(-1, "audio"))
        assertEquals(CallLogic.RemoteSlot.UNKNOWN, CallLogic.classifyRemote(-1, "video"))
    }

    @Test fun reconnectBackoffCapsAndStops() {
        assertEquals(1000L, CallLogic.reconnectDelayMs(1))
        assertEquals(2000L, CallLogic.reconnectDelayMs(2))
        assertEquals(4000L, CallLogic.reconnectDelayMs(3))
        assertEquals(8000L, CallLogic.reconnectDelayMs(4))
        assertEquals(15000L, CallLogic.reconnectDelayMs(5))
        assertNull(CallLogic.reconnectDelayMs(6))
        assertNull(CallLogic.reconnectDelayMs(0))
    }
}
