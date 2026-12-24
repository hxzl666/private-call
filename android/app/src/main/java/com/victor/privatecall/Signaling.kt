package com.victor.privatecall

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** Shared protocol (v0.2.0, room-number entry):
 * POST http://<ip:port>/api/rooms {room_id} -> {room_id, token, ws_url?}
 * WS /ws?room=<id>&token=<t>&name=<n>   (token only from the POST above)
 * client->server {type:"offer",sdp} {type:"ice",candidate} {type:"leave"} {type:"state",mic,cam,screen}
 * server->client {type:"answer",sdp} {type:"ice",candidate} {type:"peers",peers:[...]}
 *                {type:"peer-joined",peer} {type:"peer-left",peer_id} {type:"error",message}
 * Relay-only: ICE servers are the short-lived coturn credentials only.
 */

data class PeerInfo(
    val id: String,
    val name: String,
    val mic: Boolean = true,
    val cam: Boolean = true,
    val screen: Boolean = false,
)

data class RoomCreated(val roomId: String, val token: String, val created: Boolean)
data class TurnCredentials(val urls: List<String>, val username: String, val credential: String)

data class IceData(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int)

sealed interface ServerMsg {
    data class Offer(val sdp: String) : ServerMsg
    data class Answer(val sdp: String) : ServerMsg
    data class Ice(val ice: IceData) : ServerMsg
    data class Peers(val peers: List<PeerInfo>) : ServerMsg
    data class PeerJoined(val peer: PeerInfo) : ServerMsg
    data class PeerLeft(val peerId: String) : ServerMsg
    data class Error(val message: String, val fatal: Boolean = false) : ServerMsg
    data class Unknown(val type: String) : ServerMsg
}

object Signaling {
    fun createRoomBody(roomId: String, token: String? = null): String =
        JSONObject().put("room_id", roomId.trim()).apply { if (token != null) put("token", token) }.toString()

    fun turnUrl(server: String, roomId: String, token: String): String =
        "${normalizeServer(server)}/api/rooms/${URLEncoder.encode(roomId, "UTF-8")}/turn-credentials?token=${URLEncoder.encode(token, "UTF-8")}"

    fun parseTurnCredentials(json: String): TurnCredentials {
        val o = JSONObject(json)
        val arr = o.optJSONArray("urls") ?: throw IllegalArgumentException("TURN urls missing")
        return TurnCredentials((0 until arr.length()).map { arr.getString(it) }, o.getString("username"), o.getString("credential"))
    }

    fun answerMsg(sdp: String): String = JSONObject().put("type", "answer").put("sdp", sdp).toString()

    /** 128-bit random room id as 32 hex chars (matches server + web). */
    fun generateRoomId(): String {
        val b = ByteArray(16)
        java.security.SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun isValidRoomId(roomId: String): Boolean =
        roomId.trim().matches(Regex("^[a-fA-F0-9]{32}$"))

    /**
     * Server field is plain IP:port (a hostname:port also works). An explicit
     * http:// or https:// prefix is tolerated; no path/query allowed.
     */
    fun isValidServer(raw: String): Boolean {
        var s = raw.trim().trimEnd('/')
        if (s.isEmpty() || s.any { it.isWhitespace() }) return false
        s = s.removePrefix("http://").removePrefix("https://")
        if (s.isEmpty() || s.contains('/') || s.contains('?') || s.contains('#') || s.contains('@')) return false
        val hostPort = if (s.startsWith("[")) { // [ipv6]:port
            val end = s.indexOf(']')
            if (end <= 1) return false
            val rest = s.substring(end + 1)
            if (rest.isNotEmpty() && !rest.startsWith(":")) return false
            s.substring(1, end) to rest.removePrefix(":")
        } else {
            val i = s.lastIndexOf(':')
            if (i < 0) s to "" else s.substring(0, i) to s.substring(i + 1)
        }
        val (host, port) = hostPort
        if (host.isEmpty() || host.contains(':') && !s.startsWith("[")) return false
        if (port.isNotEmpty()) {
            val n = port.toIntOrNull() ?: return false
            if (n !in 1..65535) return false
        }
        return true
    }

    fun parseRoomCreated(json: String): RoomCreated {
        val o = JSONObject(json)
        return RoomCreated(o.optString("room_id").ifBlank { o.optString("roomId") }, o.optString("token"), o.optBoolean("created", false))
    }

    fun offerMsg(sdp: String): String =
        JSONObject().put("type", "offer").put("sdp", sdp).toString()

    fun iceMsg(candidate: String, sdpMid: String?, sdpMLineIndex: Int): String =
        JSONObject().put("type", "ice").put(
            "candidate",
            JSONObject()
                .put("candidate", candidate)
                .put("sdpMid", sdpMid ?: JSONObject.NULL)
                .put("sdpMLineIndex", sdpMLineIndex)
        ).toString()

    fun leaveMsg(): String = JSONObject().put("type", "leave").toString()

    fun stateMsg(mic: Boolean, cam: Boolean, screen: Boolean): String =
        JSONObject().put("type", "state").put("mic", mic).put("cam", cam)
            .put("screen", screen).toString()

    private fun parsePeer(o: JSONObject): PeerInfo = PeerInfo(
        id = o.optString("id").ifBlank { o.optString("peer_id") },
        name = o.optString("name", "对方"),
        mic = o.optBoolean("mic", true),
        cam = o.optBoolean("cam", true),
        screen = o.optBoolean("screen", false),
    )

    private fun parseIce(v: Any?): IceData? = when (v) {
        is String -> if (v.isBlank()) null else IceData(v, null, 0)
        is JSONObject -> {
            val c = v.optString("candidate")
            if (c.isBlank()) null else IceData(
                candidate = c,
                sdpMid = if (v.isNull("sdpMid")) null else v.optString("sdpMid").ifBlank { null },
                sdpMLineIndex = v.optInt("sdpMLineIndex", 0),
            )
        }
        else -> null
    }

    fun parseServerMsg(json: String): ServerMsg {
        val o = JSONObject(json)
        return when (val type = o.optString("type")) {
            "offer" -> ServerMsg.Offer(o.optString("sdp"))
            "answer" -> ServerMsg.Answer(o.optString("sdp"))
            "ice" -> parseIce(o.opt("candidate"))?.let { ServerMsg.Ice(it) }
                ?: ServerMsg.Unknown("ice-empty")
            "peers" -> {
                val arr: JSONArray = o.optJSONArray("peers") ?: JSONArray()
                ServerMsg.Peers((0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { parsePeer(it) }
                })
            }
            "peer-joined" -> o.optJSONObject("peer")?.let { ServerMsg.PeerJoined(parsePeer(it)) }
                ?: ServerMsg.Unknown(type)
            "peer-left" -> ServerMsg.PeerLeft(
                o.optString("peer_id").ifBlank {
                    o.optJSONObject("peer")?.optString("id") ?: ""
                }
            )
            "error" -> ServerMsg.Error(
                o.optString("message", "服务器错误"), o.optBoolean("fatal", false))
            else -> ServerMsg.Unknown(type)
        }
    }

    /**
     * Normalize the IP:port field: bare IP:port means plain http:// (Victor:
     * "ip和端口不就好了吗"); an explicit https:// is kept as-is.
     */
    fun normalizeServer(raw: String): String {
        var s = raw.trim().trimEnd('/')
        if (s.isEmpty()) return s
        if (!s.contains("://")) s = "https://$s"
        if (s.startsWith("http://") && !s.removePrefix("http://").substringBefore(':').let { it == "localhost" || it == "127.0.0.1" }) {
            throw IllegalArgumentException("生产环境必须使用 HTTPS/WSS")
        }
        return s
    }

    /** Display form for the input field: host:port with any scheme stripped. */
    fun serverDisplay(raw: String): String =
        raw.trim().trimEnd('/').removePrefix("http://").removePrefix("https://")

    fun httpToWs(server: String): String {
        val s = normalizeServer(server)
        return when {
            s.startsWith("https://") -> "wss://" + s.removePrefix("https://")
            s.startsWith("http://") -> "ws://" + s.removePrefix("http://")
            else -> s
        }
    }

    fun buildWsUrl(server: String, roomId: String, token: String, name: String): String {
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8")
        return "${httpToWs(server)}/ws?room=${enc(roomId)}&token=${enc(token)}&name=${enc(name)}"
    }

    /** Resolve ws_url returned by POST /api/rooms (may be relative or absolute, may lack name). */
    fun resolveWsUrl(server: String, wsUrl: String?, roomId: String, token: String, name: String): String {
        // Never trust ws_url's host: a malicious/compromised server must not
        // redirect signaling (and the token) to another host. The typed
        // server is authoritative, same as web.
        return buildWsUrl(server, roomId, token, name)
    }


    data class ParsedLink(val server: String?, val roomId: String?, val token: String?)

    /** Parse a pasted invite link / ws url / privatecall:// link. */
    fun parseLink(text: String): ParsedLink {
        val t = text.trim()
        if (t.isEmpty()) return ParsedLink(null, null, null)
        return try {
            val uri = URI(if (t.contains("://")) t else "https://$t")
            val params = mutableMapOf<String, String>()
            listOfNotNull(uri.rawQuery, uri.rawFragment).joinToString("&").split("&").forEach { kv ->
                val i = kv.indexOf('=')
                if (i > 0) params[URLDecoder.decode(kv.substring(0, i), "UTF-8")] =
                    URLDecoder.decode(kv.substring(i + 1), "UTF-8")
            }
            val server = params["server"]?.let { normalizeServer(it) }
                ?: if (uri.host != null && uri.scheme != "privatecall") {
                    val scheme = when (uri.scheme) {
                        "ws" -> "http"; "wss" -> "https"; else -> uri.scheme ?: "https"
                    }
                    val port = if (uri.port > 0) ":${uri.port}" else ""
                    "$scheme://${uri.host}$port"
                } else null
            ParsedLink(
                server = server,
                roomId = params["room"] ?: params["room_id"],
                token = params["token"],
            )
        } catch (e: Exception) {
            ParsedLink(null, null, null)
        }
    }
}
