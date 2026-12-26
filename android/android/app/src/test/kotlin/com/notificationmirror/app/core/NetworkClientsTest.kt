package com.notificationmirror.app.core

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class NetworkClientsTest {
    private lateinit var server: MockWebServer
    private val client = OkHttpClient()
    private val base get() = "http://127.0.0.1:${server.port}"
    private val req = CreateRoomRequest("PBKDF2-HMAC-SHA256", 600000, "c2FsdA", "Y2hlY2s", 28800)

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @AfterEach
    fun tearDown() {
        server.close()
    }

    @Test
    fun rejectsInsecureUrls() {
        for (bad in listOf("http://relay.example", "ws://relay.example", "wss://relay.example", "", "not a url", "relay.example", "https://", "ftp://x", "https://user@relay.example")) {
            assertThrows(InsecureUrlException::class.java, { RoomClient(client, bad) }, bad)
        }
        RoomClient(client, "https://relay.example")
        for (bad in listOf("ws://relay.example/ws", "http://relay.example", "https://relay.example", "", "::", "relay.example/ws")) {
            assertThrows(InsecureUrlException::class.java, { MirrorSocket.factory(client, bad) }, bad)
        }
        MirrorSocket.factory(client, "wss://relay.example/ws")
        assertThrows(InsecureUrlException::class.java) { RoomClient.forLoopbackTest(client, "http://10.0.0.1:80") }
        assertThrows(InsecureUrlException::class.java) { RoomClient.forLoopbackTest(client, "https://127.0.0.1:80") }
        assertThrows(InsecureUrlException::class.java) { MirrorSocket.factoryForLoopbackTest(client, "ws://localhost:80/ws") }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun createSendsOnlyProtocolFields() {
        server.enqueue(MockResponse.Builder().code(201).body("{\"code\":\"K7M2Q9XD\",\"hostToken\":\"tok\",\"expiresAt\":123}").build())
        val result = RoomClient.forLoopbackTest(client, base).create(req)
        assertEquals(CreateRoomResult.Ok(CreateRoomResponse("K7M2Q9XD", "tok", 123)), result)
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/api/rooms", r.url.encodedPath)
        val body = JSONObject(r.body!!.utf8())
        assertEquals(setOf("kdf", "salt", "check", "ttlSeconds"), body.keyNames())
        assertEquals(28800, body.getInt("ttlSeconds"))
        assertEquals(null, r.headers["Authorization"])
    }

    @Test
    fun createStatusMapping() {
        val rc = RoomClient.forLoopbackTest(client, base)
        server.enqueue(MockResponse.Builder().code(429).build())
        assertEquals(CreateRoomResult.RateLimited, rc.create(req))
        for (code in listOf(400, 200, 500, 404)) {
            server.enqueue(MockResponse.Builder().code(code).body("{\"code\":\"K7M2Q9XD\",\"hostToken\":\"t\",\"expiresAt\":1}").build())
            assertEquals(CreateRoomResult.Failed, rc.create(req), "status $code")
        }
        server.enqueue(MockResponse.Builder().code(201).body("{\"code\":\"bad\",\"hostToken\":\"t\",\"expiresAt\":1}").build())
        assertEquals(CreateRoomResult.Failed, rc.create(req))
        server.enqueue(MockResponse.Builder().code(201).body("{\"code\":\"K7M2Q9XD\",\"hostToken\":\"\",\"expiresAt\":1}").build())
        assertEquals(CreateRoomResult.Failed, rc.create(req))
        assertEquals(7, server.requestCount, "never retried")
    }

    @Test
    fun createNetworkErrorIsFailed() {
        val rc = RoomClient.forLoopbackTest(client, base)
        server.close()
        assertEquals(CreateRoomResult.Failed, rc.create(req))
    }

    @Test
    fun createTimesOutAfter15s() {
        server.enqueue(MockResponse.Builder().code(201).headersDelay(17, TimeUnit.SECONDS).body("{}").build())
        val started = System.nanoTime()
        assertEquals(CreateRoomResult.Failed, RoomClient.forLoopbackTest(client, base).create(req))
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms in 14_500..16_500, "took $ms ms")
    }

    @Test
    fun deleteSendsBearerAndMapsStatus() {
        val rc = RoomClient.forLoopbackTest(client, base)
        server.enqueue(MockResponse.Builder().code(204).build())
        assertEquals(DeleteResult.Ok, rc.delete("K7M2Q9XD", "tok"))
        val r = server.takeRequest()
        assertEquals("DELETE", r.method)
        assertEquals("/api/rooms/K7M2Q9XD", r.url.encodedPath)
        assertEquals("Bearer tok", r.headers["Authorization"])
        server.enqueue(MockResponse.Builder().code(404).build())
        assertEquals(DeleteResult.Ok, rc.delete("K7M2Q9XD", "tok"))
        server.enqueue(MockResponse.Builder().code(429).build())
        assertEquals(DeleteResult.Failed, rc.delete("K7M2Q9XD", "tok"))
        server.enqueue(MockResponse.Builder().code(500).build())
        assertEquals(DeleteResult.Failed, rc.delete("K7M2Q9XD", "tok"))
    }

    @Test
    fun deleteTimesOutAfter10s() {
        server.enqueue(MockResponse.Builder().code(204).headersDelay(12, TimeUnit.SECONDS).build())
        val started = System.nanoTime()
        assertEquals(DeleteResult.Failed, RoomClient.forLoopbackTest(client, base).delete("K7M2Q9XD", "t"))
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms in 9_500..11_500, "took $ms ms")
    }

    private class Events : HostSocket.Listener {
        val q = LinkedBlockingQueue<String>()

        override fun onReady(viewers: Int) {
            q.add("ready:$viewers")
        }

        override fun onPresence(phoneOnline: Boolean, viewers: Int) {
            q.add("presence:$viewers")
        }

        override fun onClosedByServer(reason: String) {
            q.add("closed:$reason")
        }

        override fun onServerError(code: String) {
            q.add("error:$code")
        }

        override fun onTransportFailure() {
            q.add("failure")
        }

        fun next(): String? = q.poll(5, TimeUnit.SECONDS)
    }

    /** Server side of a fake relay. */
    private class FakeRelay(val script: (WebSocket, String) -> Unit) : WebSocketListener() {
        val received = LinkedBlockingQueue<String>()

        override fun onMessage(webSocket: WebSocket, text: String) {
            received.add(text)
            script(webSocket, text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private fun socketWith(relay: FakeRelay, events: Events): HostSocket {
        server.enqueue(MockResponse.Builder().webSocketUpgrade(relay).build())
        return MirrorSocket.factoryForLoopbackTest(client, "ws://127.0.0.1:${server.port}/ws").create(events)
    }

    @Test
    fun helloPingPongAndMessages() {
        val relay =
            FakeRelay { ws, text ->
                if (text.contains("\"hello\"")) {
                    ws.send("{\"type\":\"ready\",\"role\":\"host\",\"code\":\"K7M2Q9XD\",\"viewers\":0,\"phoneOnline\":true}")
                    ws.send("{\"type\":\"ping\"}")
                    ws.send("{\"type\":\"presence\",\"phoneOnline\":true,\"viewers\":2}")
                    ws.send("{\"type\":\"error\",\"code\":\"rate_limited\"}")
                }
            }
        val events = Events()
        val s = socketWith(relay, events)
        s.open("K7M2Q9XD", "tok")
        val hello = JSONObject(relay.received.poll(5, TimeUnit.SECONDS)!!)
        assertEquals("hello", hello.getString("type"))
        assertEquals("host", hello.getString("role"))
        assertEquals("K7M2Q9XD", hello.getString("code"))
        assertEquals("tok", hello.getString("hostToken"))
        assertEquals("ready:0", events.next())
        assertEquals("{\"type\":\"pong\"}", relay.received.poll(5, TimeUnit.SECONDS))
        assertEquals("presence:2", events.next())
        assertEquals("error:rate_limited", events.next())
        assertTrue(s.send("{\"type\":\"ping\"}"))
        assertEquals("{\"type\":\"ping\"}", relay.received.poll(5, TimeUnit.SECONDS))
        assertEquals(null, relay.received.poll(300, TimeUnit.MILLISECONDS), "exactly one pong")
        s.close()
        assertFalse(s.send("x"))
        assertEquals(null, events.q.poll(500, TimeUnit.MILLISECONDS), "own close is not a failure")
    }

    @Test
    fun transportCloseIsReportedOnce() {
        val relay = FakeRelay { ws, _ -> ws.close(1001, "going away") }
        val events = Events()
        val s = socketWith(relay, events)
        s.open("K7M2Q9XD", "tok")
        assertEquals("failure", events.next())
        assertEquals(null, events.q.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun serverClosedIsNotTransportFailure() {
        val relay =
            FakeRelay { ws, _ ->
                ws.send("{\"type\":\"closed\",\"reason\":\"expired\"}")
                ws.close(1000, "expired")
            }
        val events = Events()
        socketWith(relay, events).open("K7M2Q9XD", "tok")
        assertEquals("closed:expired", events.next())
        assertEquals(null, events.q.poll(700, TimeUnit.MILLISECONDS))
    }

    @Test
    fun endingErrorIsNotTransportFailure() {
        val relay =
            FakeRelay { ws, _ ->
                ws.send("{\"type\":\"error\",\"code\":\"unauthorized\"}")
                ws.close(1008, "unauthorized")
            }
        val events = Events()
        socketWith(relay, events).open("K7M2Q9XD", "tok")
        assertEquals("error:unauthorized", events.next())
        assertEquals(null, events.q.poll(700, TimeUnit.MILLISECONDS))
    }

    @Test
    fun connectFailureIsReported() {
        val events = Events()
        val port = server.port
        server.close()
        MirrorSocket.factoryForLoopbackTest(client, "ws://127.0.0.1:$port/ws").create(events).open("K7M2Q9XD", "t")
        assertEquals("failure", events.next())
    }

    @Suppress("unused")
    private fun unused(r: Response) = r
}
