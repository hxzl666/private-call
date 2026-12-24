package com.victor.privatecall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalingTest {
    @Test fun parseAnswer() {
        val m = Signaling.parseServerMsg("""{"type":"answer","sdp":"v=0..."}""")
        assertEquals(ServerMsg.Answer("v=0..."), m)
    }

    @Test fun parseIceObject() {
        val m = Signaling.parseServerMsg(
            """{"type":"ice","candidate":{"candidate":"candidate:1 1 udp 1 1.2.3.4 5000 typ host","sdpMid":"0","sdpMLineIndex":0}}"""
        ) as ServerMsg.Ice
        assertTrue(m.ice.candidate.startsWith("candidate:"))
        assertEquals("0", m.ice.sdpMid)
        assertEquals(0, m.ice.sdpMLineIndex)
    }

    @Test fun parseIceString() {
        val m = Signaling.parseServerMsg("""{"type":"ice","candidate":"candidate:x"}""") as ServerMsg.Ice
        assertEquals("candidate:x", m.ice.candidate)
        assertNull(m.ice.sdpMid)
    }

    @Test fun parsePeersAndJoinedLeft() {
        val peers = Signaling.parseServerMsg(
            """{"type":"peers","peers":[{"id":"a","name":"她","mic":true,"cam":false,"screen":true}]}"""
        ) as ServerMsg.Peers
        assertEquals(1, peers.peers.size)
        assertEquals(false, peers.peers[0].cam)
        assertEquals(true, peers.peers[0].screen)

        val joined = Signaling.parseServerMsg(
            """{"type":"peer-joined","peer":{"id":"b","name":"他"}}"""
        ) as ServerMsg.PeerJoined
        assertEquals("b", joined.peer.id)
        assertEquals(true, joined.peer.mic)

        val left = Signaling.parseServerMsg("""{"type":"peer-left","peer_id":"b"}""") as ServerMsg.PeerLeft
        assertEquals("b", left.peerId)
    }

    @Test fun parseErrorAndUnknown() {
        assertEquals(
            ServerMsg.Error("room full"),
            Signaling.parseServerMsg("""{"type":"error","message":"room full"}""")
        )
        assertTrue(Signaling.parseServerMsg("""{"type":"ping"}""") is ServerMsg.Unknown)
    }

    @Test fun buildClientMsgs() {
        assertTrue(Signaling.offerMsg("sdp1").contains("\"type\":\"offer\""))
        assertTrue(Signaling.stateMsg(mic = false, cam = true, screen = true).contains("\"mic\":false"))
        assertTrue(Signaling.leaveMsg().contains("leave"))
        val ice = Signaling.iceMsg("candidate:y", "1", 1)
        val back = Signaling.parseServerMsg(ice) as ServerMsg.Ice
        assertEquals("candidate:y", back.ice.candidate)
        assertEquals("1", back.ice.sdpMid)
    }

    @Test fun roomCreatedAndWsUrl() {
        val room = "0123456789abcdef0123456789abcdef"
        val r = Signaling.parseRoomCreated("{\"room_id\":\"$room\",\"token\":\"t1\",\"created\":true}")
        assertEquals(room, r.roomId)
        assertEquals("t1", r.token)
        assertEquals(true, r.created)
        val ws = Signaling.buildWsUrl("https://call.example.com:8443", r.roomId, r.token, "Victor")
        assertEquals("wss://call.example.com:8443/ws?room=$room&token=<redacted>&name=Victor", ws)
    }

    @Test fun joinWithInviteToken() {
        val room = "0123456789abcdef0123456789abcdef"
        assertEquals("{\"room_id\":\"$room\"}", Signaling.createRoomBody(" $room "))
        assertTrue(Signaling.createRoomBody(room, "tok").contains("\"token\":\"tok\""))
        // Bare host means https; plain http only for localhost dev.
        assertEquals("https://call.example.com:8443", Signaling.normalizeServer("call.example.com:8443"))
        assertEquals("http://127.0.0.1:8080", Signaling.normalizeServer("http://127.0.0.1:8080/"))
        assertEquals("call.example.com:8443", Signaling.serverDisplay("https://call.example.com:8443/"))
        val ws = Signaling.buildWsUrl("call.example.com", room, "tok", "Android")
        assertEquals("wss://call.example.com/ws?room=$room&token=<redacted>&name=Android", ws)
    }

    @Test fun serverAndRoomValidation() {
        assertTrue(Signaling.isValidServer("call.example.com:8443"))
        assertTrue(Signaling.isValidServer("https://call.example.com"))
        assertTrue(Signaling.isValidServer("[::1]:8080"))
        assertEquals(false, Signaling.isValidServer(""))
        assertEquals(false, Signaling.isValidServer("call.example.com:99999"))
        assertEquals(false, Signaling.isValidServer("call.example.com/path"))
        assertTrue(Signaling.isValidRoomId("0123456789abcdef0123456789abcdef"))
        assertEquals(false, Signaling.isValidRoomId("123456"))
        assertEquals(false, Signaling.isValidRoomId("  "))
    }

    @Test fun generateRoomIdIs128BitHex() {
        repeat(200) {
            val id = Signaling.generateRoomId()
            assertTrue(id, id.matches(Regex("^[a-f0-9]{32}$")))
            assertTrue(Signaling.isValidRoomId(id))
        }
    }

    @Test fun parseInviteLink() {
        val p = Signaling.parseLink("https://call.example.com/?room=abc&token=xyz")
        assertEquals("https://call.example.com", p.server)
        assertEquals("abc", p.roomId)
        assertEquals("xyz", p.token)
        val p2 = Signaling.parseLink("privatecall://join?server=https%3A%2F%2Fa.b&room=r&token=t")
        assertEquals("https://a.b", p2.server)
        assertEquals("r", p2.roomId)
    }
}
