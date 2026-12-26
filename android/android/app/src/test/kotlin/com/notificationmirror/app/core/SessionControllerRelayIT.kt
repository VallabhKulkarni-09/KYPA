package com.notificationmirror.app.core

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * JVM host -> real relay (server/) on loopback -> Node viewers (Req 20.3, task 11.1).
 * Run with `./gradlew integrationTest`. Needs Node and `npm ci --prefix server`.
 * Synthetic content only; the secret is never printed.
 */
@Tag("integration")
@Timeout(value = 300, unit = TimeUnit.SECONDS)
class SessionControllerRelayIT {
    private val repoRoot = File(System.getProperty("nm.repoRoot"))
    private val serverDir = File(repoRoot, "server")
    private val secret = "integration-plum-river-quiet"
    private val port = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private val base = "http://127.0.0.1:$port"
    private var relay: Process? = null
    private val children = mutableListOf<Process>()

    /** Records raw TCP sockets so the test can cut the host connection like a network drop. */
    private class TrackingSocketFactory : SocketFactory() {
        val sockets: MutableList<Socket> = Collections.synchronizedList(mutableListOf())

        private fun track(s: Socket) = s.also { sockets += it }

        override fun createSocket(): Socket = track(Socket())

        override fun createSocket(host: String, port: Int): Socket = track(Socket(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            track(Socket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket = track(Socket(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            track(Socket(address, port, localAddress, localPort))
    }

    private class CountingRooms(private val inner: RoomApi) : RoomApi {
        @Volatile var creates = 0

        @Volatile var deletes = 0

        override fun create(req: CreateRoomRequest): CreateRoomResult {
            creates++
            return inner.create(req)
        }

        override fun delete(code: String, hostToken: String): DeleteResult {
            deletes++
            return inner.delete(code, hostToken)
        }
    }

    private class Lines(p: Process) {
        val q = LinkedBlockingQueue<String>()

        init {
            Thread {
                p.inputStream.bufferedReader().forEachLine { q.add(it) }
            }.apply { isDaemon = true }.start()
        }

        fun await(timeoutMs: Long = 30_000, pred: (String) -> Boolean): String {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) fail<Unit>("timed out waiting for viewer output")
                val line = q.poll(left, TimeUnit.MILLISECONDS) ?: continue
                if (pred(line)) return line
            }
        }
    }

    @AfterEach
    fun cleanUp() {
        children.forEach { it.destroyForcibly() }
        relay?.destroyForcibly()
    }

    private fun run(vararg cmd: String, dir: File = repoRoot, timeoutS: Long = 180) {
        val p = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).redirectOutput(DISCARD).start()
        assertTrue(p.waitFor(timeoutS, TimeUnit.SECONDS), "${cmd.joinToString(" ")} timed out")
        assertEquals(0, p.exitValue(), "${cmd.joinToString(" ")} failed")
    }

    private fun startRelay() {
        val pb = ProcessBuilder("node", "dist/server.js").directory(serverDir)
        pb.environment().putAll(mapOf("HOST" to "127.0.0.1", "PORT" to port.toString(), "LOGGING" to "false"))
        pb.redirectErrorStream(true).redirectOutput(DISCARD)
        relay = pb.start()
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
                return
            } catch (_: Exception) {
                Thread.sleep(200)
            }
        }
        fail<Unit>("relay did not accept connections on 127.0.0.1:$port within 30 s") // fail, never skip (Req 20.8)
    }

    private fun viewer(script: String, code: String): Lines {
        val pb = ProcessBuilder("node", script, "--base-url", base, "--code", code, "--secret", secret).directory(repoRoot)
        pb.environment()["NM_REPO_ROOT"] = repoRoot.absolutePath
        pb.redirectError(DISCARD)
        val p = pb.start()
        children += p
        return Lines(p)
    }

    private fun awaitStatus(c: SessionController, timeoutMs: Long = 60_000, pred: (StatusSnapshot) -> Boolean): StatusSnapshot {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = c.status
            if (pred(s)) return s
            Thread.sleep(50)
        }
        fail<Unit>("timed out waiting for status; last state ${c.status.state} ${c.status.endReason}")
        error("unreachable")
    }

    @Test
    fun hostToRelayToViewer() {
        run("npm", "run", "build", dir = serverDir)
        startRelay()

        val sockets = TrackingSocketFactory()
        val http = OkHttpClient.Builder().socketFactory(sockets).build()
        val rooms = CountingRooms(RoomClient.forLoopbackTest(http, base))
        val executor = ThreadSerialExecutor("nm-it")
        val config = SessionConfig(iterations = 100_000) // server minimum keeps the run short
        val controller =
            SessionController(
                roomsProvider = { rooms },
                socketsProvider = { MirrorSocket.factoryForLoopbackTest(http, "ws://127.0.0.1:$port/ws") },
                clock = SystemClock,
                random = JcaRandom(),
                executor = executor,
                onStatus = {},
                config = config,
                viewerBaseUrl = base,
            )

        // (a) pairing
        controller.start(secret.toCharArray(), 3600)
        val live = awaitStatus(controller) { it.state == SessionState.Live }
        val code = live.code!!
        val human = viewer("server/tools/fake-viewer.mjs", code)
        human.await { it.startsWith("Viewer ready") }
        val json = viewer("android/android/app/src/test/node/json-viewer.mjs", code)
        json.await { it.contains("\"ready\"") }
        awaitStatus(controller) { it.viewers == 2 }

        // (b) live events decrypt to the exact plaintext, seq 1, 2, 3
        val sent =
            (1..3).map { i ->
                PlainEvent(Kind.POSTED, "0|com.example|$i|null|10001", "com.example", "Example", "Hello $i", "Synthetic \"text\" ✓ \uD83D\uDE00 $i", System.currentTimeMillis(), false)
            }
        sent.forEach(controller::submit)
        for ((i, e) in sent.withIndex()) {
            val line = JSONObject(json.await { it.contains("\"seq\"") })
            assertEquals(i + 1L, line.getLong("seq"))
            assertEquals(Wire.plaintextJson(e), line.getString("plaintext"))
            assertEquals(e, Wire.parsePlaintext(line.getString("plaintext")))
        }
        human.await { it == "[posted] Example: Hello 3 — Synthetic \"text\" ✓ \uD83D\uDE00 3" }

        // (c) cut the host TCP connection: back to Live on the same code within the grace period
        val cutAt = System.currentTimeMillis()
        synchronized(sockets.sockets) { sockets.sockets.forEach { it.close() } }
        awaitStatus(controller, 30_000) { it.state == SessionState.Reconnecting }
        awaitStatus(controller, 110_000) { it.state == SessionState.Live }
        assertTrue(System.currentTimeMillis() - cutAt < 110_000)
        assertEquals(code, controller.status.code)
        val next = PlainEvent(Kind.UPDATED, "0|com.example|3|null|10001", "com.example", "Example", "After reconnect", "x", System.currentTimeMillis(), false)
        controller.submit(next)
        val after = JSONObject(json.await { it.contains("\"seq\"") })
        assertEquals(4L, after.getLong("seq"))
        assertEquals(next, Wire.parsePlaintext(after.getString("plaintext")))
        assertEquals(1, rooms.creates)

        // (d) stop sends DELETE and reaches Ended
        controller.stop()
        awaitStatus(controller) { it.state == SessionState.Ended }
        assertEquals(EndReason.UserStopped, controller.status.endReason)
        assertEquals(1, rooms.deletes)
        json.await { it.contains("\"closed\":\"disconnected\"") }
        human.await { it == "Session closed: disconnected" }
        val lookup = http.newCall(Request.Builder().url("$base/api/rooms/$code").build()).execute()
        assertEquals(404, lookup.code)
        lookup.close()

        // (e) relay restart: the session ends within 110 s and no new room is created
        controller.start(secret.toCharArray(), 3600)
        awaitStatus(controller) { it.state == SessionState.Live }
        val createsBefore = rooms.creates
        relay!!.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        val killedAt = System.currentTimeMillis()
        startRelay()
        val ended = awaitStatus(controller, 110_000) { it.state == SessionState.Ended }
        assertTrue(System.currentTimeMillis() - killedAt <= 110_000)
        assertTrue(ended.endReason in setOf(EndReason.InvalidCode, EndReason.ServerShutdown, EndReason.PhoneOfflineTooLong), "end reason ${ended.endReason}")
        assertEquals(createsBefore, rooms.creates, "no new room after the relay restart")
        executor.shutdown()
    }
}

/** Redirect.DISCARD is not in the Android compile API; write to the null device instead. */
private val DISCARD: ProcessBuilder.Redirect =
    ProcessBuilder.Redirect.to(File(if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null"))
