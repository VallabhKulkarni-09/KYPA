package com.notificationmirror.app.core

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Request body of `POST /api/rooms` (protocol §3). Only these fields leave the phone. */
data class CreateRoomRequest(
    val kdfAlg: String,
    val iterations: Int,
    val salt: String,
    val check: String,
    val ttlSeconds: Int,
)

data class CreateRoomResponse(val code: String, val hostToken: String, val expiresAt: Long) {
    override fun toString(): String = "CreateRoomResponse(<redacted>)"
}

sealed interface ServerMessage {
    data class Ready(val viewers: Int) : ServerMessage

    data class Presence(val phoneOnline: Boolean, val viewers: Int) : ServerMessage

    data object Ping : ServerMessage

    data object Pong : ServerMessage

    data object Event : ServerMessage

    data class Closed(val reason: String) : ServerMessage

    data class Error(val code: String) : ServerMessage

    data class Unknown(val type: String) : ServerMessage

    data object Malformed : ServerMessage
}

/**
 * JSON building and parsing for protocol v1. Output is written by hand so that field
 * order, integer `ts` and escaping are exact; parsing uses org.json (built into Android,
 * a test dependency on the JVM).
 */
object Wire {
    const val CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    private val CODE_REGEX = Regex("^[$CODE_ALPHABET]{8}$")

    /** `error` codes that end the session (Req 13.5 to 13.8). */
    val SESSION_ENDING_ERRORS: Map<String, EndReason> =
        mapOf(
            "invalid_code" to EndReason.InvalidCode,
            "unauthorized" to EndReason.Unauthorized,
            "replaced" to EndReason.Replaced,
            "bad_message" to EndReason.InternalError,
            "unknown_type" to EndReason.InternalError,
            "frame_too_large" to EndReason.InternalError,
            "not_hello" to EndReason.InternalError,
            "invalid_role" to EndReason.InternalError,
        )

    fun closedReason(reason: String): EndReason =
        when (reason) {
            "expired" -> EndReason.ServerExpired
            "disconnected" -> EndReason.ServerDisconnected
            "idle" -> EndReason.ServerIdle
            "limit" -> EndReason.ServerLimit
            "shutdown" -> EndReason.ServerShutdown
            else -> EndReason.ServerDisconnected
        }

    fun isValidCode(code: String?): Boolean = code != null && CODE_REGEX.matches(code)

    fun plaintextJson(e: PlainEvent): String =
        buildString {
            append("{\"kind\":").appendJsonString(e.kind.wire)
            append(",\"id\":").appendJsonString(e.id)
            append(",\"pkg\":").appendJsonString(e.pkg)
            append(",\"app\":").appendJsonString(e.app)
            append(",\"title\":").appendJsonString(e.title)
            append(",\"text\":").appendJsonString(e.text)
            append(",\"ts\":").append(e.ts)
            append(",\"hidden\":").append(e.hidden)
            append('}')
        }

    fun plaintextUtf8Size(e: PlainEvent): Int = plaintextJson(e).toByteArray(Charsets.UTF_8).size

    /** Inverse of [plaintextJson]; used by tests. Throws on any missing or mistyped field. */
    fun parsePlaintext(json: String): PlainEvent {
        val o = JSONObject(json)
        val ts = o.get("ts")
        require(ts is Number && ts.toDouble() == ts.toLong().toDouble()) { "ts must be an integer" }
        return PlainEvent(
            kind = Kind.fromWire(o.getString("kind")),
            id = o.requireString("id"),
            pkg = o.requireString("pkg"),
            app = o.requireString("app"),
            title = o.requireString("title"),
            text = o.requireString("text"),
            ts = ts.toLong(),
            hidden = o.get("hidden") as Boolean,
        )
    }

    fun eventFrame(env: Envelope): String =
        buildString {
            append("{\"type\":\"event\",\"envelope\":{\"v\":").append(env.v)
            append(",\"seq\":").append(env.seq)
            append(",\"nonce\":").appendJsonString(env.nonce)
            append(",\"ct\":").appendJsonString(env.ct)
            append("}}")
        }

    fun hello(code: String, hostToken: String): String =
        buildString {
            append("{\"type\":\"hello\",\"role\":\"host\",\"code\":").appendJsonString(code)
            append(",\"hostToken\":").appendJsonString(hostToken)
            append('}')
        }

    fun ping(): String = "{\"type\":\"ping\"}"

    fun pong(): String = "{\"type\":\"pong\"}"

    fun createRoomBody(r: CreateRoomRequest): String =
        buildString {
            append("{\"kdf\":{\"alg\":").appendJsonString(r.kdfAlg)
            append(",\"iter\":").append(r.iterations)
            append("},\"salt\":").appendJsonString(r.salt)
            append(",\"check\":").appendJsonString(r.check)
            append(",\"ttlSeconds\":").append(r.ttlSeconds)
            append('}')
        }

    /** Null unless the body has a valid code, a non-empty token and an integer expiry. */
    fun parseCreateRoomResponse(body: String): CreateRoomResponse? =
        try {
            val o = JSONObject(JSONTokener(body))
            val code = o.opt("code") as? String
            val token = o.opt("hostToken") as? String
            val expires = o.opt("expiresAt") as? Number
            if (!isValidCode(code) || token.isNullOrEmpty() || expires == null) {
                null
            } else {
                CreateRoomResponse(code!!, token, expires.toLong())
            }
        } catch (_: JSONException) {
            null
        } catch (_: ClassCastException) {
            null
        }

    fun parseServerMessage(text: String): ServerMessage {
        val o =
            try {
                val value = JSONTokener(text).nextValue()
                value as? JSONObject ?: return ServerMessage.Malformed
            } catch (_: JSONException) {
                return ServerMessage.Malformed
            }
        val type = o.opt("type") as? String ?: return ServerMessage.Malformed
        return when (type) {
            "ready" -> ServerMessage.Ready(o.intOrZero("viewers"))
            "presence" -> ServerMessage.Presence(o.opt("phoneOnline") == true, o.intOrZero("viewers"))
            "ping" -> ServerMessage.Ping
            "pong" -> ServerMessage.Pong
            "event" -> ServerMessage.Event
            "closed" -> ServerMessage.Closed(o.opt("reason") as? String ?: "")
            "error" -> ServerMessage.Error(o.opt("code") as? String ?: "")
            else -> ServerMessage.Unknown(type)
        }
    }

    private fun JSONObject.intOrZero(name: String): Int {
        val n = opt(name) as? Number ?: return 0
        return n.toInt().coerceIn(0, 1_000)
    }

    private fun JSONObject.requireString(name: String): String =
        get(name) as? String ?: throw JSONException("$name must be a string")

    /** RFC 8259 string with control characters, `"` and `\` escaped; lone surrogates as \uXXXX. */
    internal fun StringBuilder.appendJsonString(s: String): StringBuilder {
        append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                c == '\b' -> append("\\b")
                c == '\u000C' -> append("\\f")
                c < ' ' -> appendUnicodeEscape(c)
                Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                    append(c).append(s[i + 1])
                    i++
                }
                Character.isSurrogate(c) -> appendUnicodeEscape(c)
                else -> append(c)
            }
            i++
        }
        append('"')
        return this
    }

    private fun StringBuilder.appendUnicodeEscape(c: Char) {
        append("\\u")
        val hex = Integer.toHexString(c.code)
        repeat(4 - hex.length) { append('0') }
        append(hex)
    }
}
