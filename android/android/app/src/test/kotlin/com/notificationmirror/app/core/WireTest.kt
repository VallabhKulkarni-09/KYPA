package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class WireTest {
    private val eventArb =
        Arb.bind(
            Arb.enum<Kind>(),
            unicodeArb(),
            unicodeArb(),
            unicodeArb(),
            unicodeArb(),
            unicodeArb(400),
            Arb.long(0L..(1L shl 53)),
            Arb.boolean(),
        ) { kind, id, pkg, app, title, text, ts, hidden -> PlainEvent(kind, id, pkg, app, title, text, ts, hidden) }

    /** Property 1 (JSON part), Req 8.9. */
    @Test
    fun plaintextJsonRoundTrips() =
        runBlocking<Unit> {
            checkAll(PROP, eventArb) { e ->
                assertEquals(e, Wire.parsePlaintext(Wire.plaintextJson(e)))
            }
        }

    @Test
    fun plaintextRoundTripsAtMaximumLengths() {
        val e = PlainEvent(Kind.POSTED, "k", "p", "\uD83D\uDE00".repeat(100), "\"\\".repeat(100), "\u0001\n".repeat(1000), 1L, false)
        assertEquals(e, Wire.parsePlaintext(Wire.plaintextJson(e)))
    }

    @Test
    fun plaintextHasExactlyEightFieldsAndIntegerTs() {
        val json = Wire.plaintextJson(PlainEvent(Kind.REMOVED, "id", "pkg", "", "", "", 1765800000000L, false))
        val o = JSONObject(json)
        assertEquals(setOf("kind", "id", "pkg", "app", "title", "text", "ts", "hidden"), o.keyNames())
        assertEquals("{\"kind\":\"removed\",\"id\":\"id\",\"pkg\":\"pkg\",\"app\":\"\",\"title\":\"\",\"text\":\"\",\"ts\":1765800000000,\"hidden\":false}", json)
    }

    @Test
    fun escapesControlCharacters() {
        val json = Wire.plaintextJson(PlainEvent(Kind.POSTED, "\u0000\u001F", "\"", "\\", "\t", "\uD83D\uDE00", 0, true))
        assert(json.contains("\\u0000\\u001f"))
        assert(json.contains("\"pkg\":\"\\\"\""))
        assert(json.contains("\uD83D\uDE00"))
    }

    @Test
    fun framesAndBodies() {
        assertEquals("{\"type\":\"event\",\"envelope\":{\"v\":1,\"seq\":7,\"nonce\":\"n\",\"ct\":\"c\"}}", Wire.eventFrame(Envelope(1, 7, "n", "c")))
        assertEquals("{\"type\":\"hello\",\"role\":\"host\",\"code\":\"K7M2Q9XD\",\"hostToken\":\"t\"}", Wire.hello("K7M2Q9XD", "t"))
        assertEquals("{\"type\":\"ping\"}", Wire.ping())
        assertEquals("{\"type\":\"pong\"}", Wire.pong())
        val body = JSONObject(Wire.createRoomBody(CreateRoomRequest("PBKDF2-HMAC-SHA256", 600000, "s", "c", 28800)))
        assertEquals(setOf("kdf", "salt", "check", "ttlSeconds"), body.keyNames())
        assertEquals(setOf("alg", "iter"), body.getJSONObject("kdf").keyNames())
    }

    @Test
    fun createRoomResponseValidation() {
        assertEquals("K7M2Q9XD", Wire.parseCreateRoomResponse("{\"code\":\"K7M2Q9XD\",\"hostToken\":\"t\",\"expiresAt\":5}")?.code)
        assertNull(Wire.parseCreateRoomResponse("{\"code\":\"K7M2Q9X\",\"hostToken\":\"t\",\"expiresAt\":5}"))
        assertNull(Wire.parseCreateRoomResponse("{\"code\":\"K7M2Q9X0\",\"hostToken\":\"t\",\"expiresAt\":5}"))
        assertNull(Wire.parseCreateRoomResponse("{\"code\":\"K7M2Q9XD\",\"hostToken\":\"\",\"expiresAt\":5}"))
        assertNull(Wire.parseCreateRoomResponse("{\"code\":\"K7M2Q9XD\",\"expiresAt\":5}"))
        assertNull(Wire.parseCreateRoomResponse("not json"))
        assertNull(Wire.parseCreateRoomResponse("[]"))
    }

    /** Task 2.4, Req 13.9, 13.11. */
    @Test
    fun parsesServerMessages() {
        assertEquals(ServerMessage.Ready(2), Wire.parseServerMessage("{\"type\":\"ready\",\"role\":\"host\",\"code\":\"X\",\"viewers\":2,\"phoneOnline\":true}"))
        assertEquals(ServerMessage.Presence(true, 1), Wire.parseServerMessage("{\"type\":\"presence\",\"phoneOnline\":true,\"viewers\":1}"))
        assertEquals(ServerMessage.Ping, Wire.parseServerMessage("{\"type\":\"ping\"}"))
        assertEquals(ServerMessage.Pong, Wire.parseServerMessage("{\"type\":\"pong\"}"))
        assertEquals(ServerMessage.Event, Wire.parseServerMessage("{\"type\":\"event\",\"envelope\":{}}"))
        assertEquals(ServerMessage.Closed("idle"), Wire.parseServerMessage("{\"type\":\"closed\",\"reason\":\"idle\"}"))
        assertEquals(ServerMessage.Error("rate_limited"), Wire.parseServerMessage("{\"type\":\"error\",\"code\":\"rate_limited\",\"message\":\"x\"}"))
        assertEquals(ServerMessage.Unknown("future"), Wire.parseServerMessage("{\"type\":\"future\"}"))
        assertEquals(ServerMessage.Malformed, Wire.parseServerMessage("{not json"))
        assertEquals(ServerMessage.Malformed, Wire.parseServerMessage("{}"))
        assertEquals(ServerMessage.Malformed, Wire.parseServerMessage("{\"type\":5}"))
        assertEquals(ServerMessage.Malformed, Wire.parseServerMessage("[1]"))
        assertEquals(ServerMessage.Malformed, Wire.parseServerMessage(""))
    }

    @Test
    fun closedReasonMapping() {
        assertEquals(EndReason.ServerExpired, Wire.closedReason("expired"))
        assertEquals(EndReason.ServerDisconnected, Wire.closedReason("disconnected"))
        assertEquals(EndReason.ServerIdle, Wire.closedReason("idle"))
        assertEquals(EndReason.ServerLimit, Wire.closedReason("limit"))
        assertEquals(EndReason.ServerShutdown, Wire.closedReason("shutdown"))
        assertEquals(EndReason.ServerDisconnected, Wire.closedReason("something-new"))
    }
}
