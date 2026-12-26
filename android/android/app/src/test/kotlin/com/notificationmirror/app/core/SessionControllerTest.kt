package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import nm.crypto.CryptoEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SessionControllerTest {
    // ---------------- Property 9: Ordering ----------------

    private enum class Op { Submit, Submit2, Reject, Accept, Fail, Ready, RateLimited, EncFail }

    @Test
    fun orderingQueueAndDropCount() =
        runBlocking<Unit> {
            checkAll(PROP, Arb.list(Arb.enum<Op>(), 1..150)) { ops ->
                var encFail = false
                val h = SessionHarness(aead = AeadEncrypt { k, n, a, p -> if (encFail) error("x") else CryptoEngine.aesGcmEncrypt(k, n, a, p) })
                h.startLive()
                var rateLimited = 0
                var encFailures = 0
                for (op in ops) {
                    when (op) {
                        Op.Submit, Op.Submit2 -> h.submit()
                        Op.Reject -> h.socket.accept = false
                        Op.Accept -> h.socket.accept = true
                        Op.Fail -> if (!h.socket.closed) h.socket.fail()
                        Op.Ready -> {
                            if (h.socket.closed) {
                                h.controller.onNetworkAvailable()
                                h.exec.runPending()
                            }
                            h.socket.ready(1)
                        }
                        Op.RateLimited -> if (!h.socket.closed) {
                            h.socket.error("rate_limited")
                            rateLimited++
                        }
                        Op.EncFail -> {
                            encFail = true
                            val before = h.controller.status.droppedCount
                            h.submit()
                            if (h.controller.status.droppedCount > before) encFailures++
                            encFail = false
                        }
                    }
                    assertTrue(h.controller.queuedFrames <= 50)
                }
                val seqs = h.allEventFrames().map(::seqOf)
                assertEquals(seqs.sorted().distinct(), seqs, "strictly increasing seq")
                val assigned = h.controller.lastSeqForTest ?: 0
                val overflow = assigned - seqs.size - h.controller.queuedFrames
                assertEquals(overflow + encFailures + rateLimited, h.controller.status.droppedCount.toLong())
            }
        }

    // ---------------- Property 10: Reconnect bound ----------------

    private enum class Step { Wait, FailAttempt, Ready, Network }

    @Test
    fun reconnectBound() =
        runBlocking<Unit> {
            val stepArb = Arb.bind(Arb.enum<Step>(), Arb.long(0L..40_000L)) { s, ms -> s to ms }
            checkAll(PROP, Arb.list(stepArb, 1..30)) { steps ->
                val h = SessionHarness()
                h.startLive()
                h.submit()
                h.submit()
                val lastSeqBefore = h.controller.lastSeqForTest!!
                val firstFailure = h.clock.now
                h.socket.fail()
                assertEquals(SessionState.Reconnecting, h.state)
                for ((step, ms) in steps) {
                    if (h.state != SessionState.Reconnecting) break
                    when (step) {
                        Step.Wait -> h.exec.advance(ms)
                        Step.FailAttempt -> {
                            h.exec.advance(ms)
                            if (h.state == SessionState.Reconnecting && !h.socket.closed) h.socket.fail()
                        }
                        Step.Network -> {
                            h.exec.advance(ms)
                            h.controller.onNetworkAvailable()
                            h.exec.runPending()
                        }
                        Step.Ready -> {
                            h.exec.advance(ms)
                            if (h.state == SessionState.Reconnecting && !h.socket.closed && h.socket.opened != null) h.socket.ready(1)
                        }
                    }
                }
                if (h.state == SessionState.Reconnecting) h.exec.advance(200_000)
                assertEquals(1, h.rooms.creates.size, "never POSTs while reconnecting")
                when (h.state) {
                    SessionState.Live -> {
                        assertEquals(TEST_CODE to TEST_TOKEN, h.socket.opened)
                        h.submit()
                        assertEquals(lastSeqBefore + 1, seqOf(h.socket.eventFrames.last()))
                    }
                    SessionState.Ended -> {
                        assertEquals(EndReason.PhoneOfflineTooLong, h.controller.status.endReason)
                        assertTrue(h.sockets.all { it.closed })
                        val endedAt = h.endedAt!!
                        assertTrue(endedAt - firstFailure <= 110_000, "ended ${endedAt - firstFailure} ms after the first failure")
                    }
                    else -> error("unexpected ${h.state}")
                }
            }
        }

    @Test
    fun graceDeadlineIsExactAndNotMovedByNetwork() {
        val h = SessionHarness()
        h.startLive()
        val t0 = h.clock.now
        h.socket.fail()
        var endedAt: Long? = null
        while (h.state != SessionState.Ended) {
            h.exec.advance(500)
            h.controller.onNetworkAvailable()
            h.exec.runPending()
            if (!h.socket.closed && h.socket.opened != null) h.socket.fail()
            if (h.state == SessionState.Ended) endedAt = h.clock.now
        }
        assertEquals(EndReason.PhoneOfflineTooLong, h.controller.status.endReason)
        assertTrue(endedAt!! - t0 <= 110_000, "ended after ${endedAt - t0} ms")
        val socketsAtEnd = h.sockets.size
        h.exec.advance(300_000)
        assertEquals(socketsAtEnd, h.sockets.size, "no connection after Ended")
    }

    @Test
    fun reconnectAttemptsAreReported() {
        val h = SessionHarness()
        h.startLive()
        h.socket.fail()
        assertEquals(1, h.controller.status.reconnectAttempt)
        h.controller.onNetworkAvailable()
        h.exec.runPending()
        h.socket.fail()
        assertEquals(2, h.controller.status.reconnectAttempt)
        h.socket.let { } // attempt 2 scheduled
        h.controller.onNetworkAvailable()
        h.exec.runPending()
        h.socket.ready(0)
        assertEquals(SessionState.Live, h.state)
        assertNull(h.controller.status.reconnectAttempt)
        h.socket.fail()
        assertEquals(1, h.controller.status.reconnectAttempt, "counter reset after ready")
    }

    // ---------------- Property 15: Server close is final ----------------

    @Test
    fun serverCloseIsFinal() =
        runBlocking<Unit> {
            val closedReasons = listOf("expired", "disconnected", "idle", "limit", "shutdown", "weird")
            val errors = Wire.SESSION_ENDING_ERRORS.keys.toList()
            val inputs = closedReasons.map { "closed" to it } + errors.map { "error" to it }
            checkAll(PROP, Arb.element(inputs), Arb.int(0..2)) { (type, value), stateChoice ->
                val h = SessionHarness()
                h.start()
                if (stateChoice >= 1) h.socket.ready(1)
                if (stateChoice == 2) {
                    h.socket.fail()
                    h.controller.onNetworkAvailable()
                    h.exec.runPending()
                }
                val s = h.socket
                if (type == "closed") s.closedByServer(value) else s.error(value)
                val expected = if (type == "closed") Wire.closedReason(value) else Wire.SESSION_ENDING_ERRORS.getValue(value)
                assertEquals(SessionState.Ended, h.state)
                assertEquals(expected, h.controller.status.endReason)
                val count = h.sockets.size
                s.fail()
                s.closedByServer("expired")
                s.error("replaced")
                s.ready(2)
                h.controller.onNetworkAvailable()
                h.exec.advance(300_000)
                assertEquals(count, h.sockets.size)
                assertEquals(expected, h.controller.status.endReason)
                assertEquals(SessionState.Ended, h.state)
                assertTrue(h.rooms.deletes.isEmpty())
            }
        }

    // ---------------- Property 3: Fresh material per session ----------------

    @Test
    fun freshMaterialEverySession() {
        val h = SessionHarness(random = JcaRandom())
        val salts = mutableSetOf<String>()
        val checkNonces = mutableSetOf<String>()
        val prefixes = mutableSetOf<String>()
        repeat(100) { i ->
            h.startLive()
            h.submit()
            h.submit()
            val frames = h.socket.eventFrames
            assertEquals(listOf(1L, 2L), frames.map(::seqOf), "seq restarts at 1")
            val req = h.rooms.creates.last()
            assertTrue(salts.add(req.salt))
            assertTrue(checkNonces.add(CryptoEngine.base64UrlEncode(CryptoEngine.base64UrlDecode(req.check).copyOf(12))))
            val nonce = org.json.JSONObject(frames.first()).getJSONObject("envelope").getString("nonce")
            assertTrue(prefixes.add(CryptoEngine.base64UrlEncode(CryptoEngine.base64UrlDecode(nonce).copyOf(4))), "prefix $i")
            h.controller.stop(EndReason.ServiceDestroyed)
            h.exec.runPending()
            assertEquals(SessionState.Ended, h.state)
            assertNull(h.controller.lastSeqForTest)
            assertEquals(0, h.controller.queuedFrames)
        }
    }

    // ---------------- Property 13 (JVM part): status secrecy ----------------

    @Test
    fun statusNeverContainsSecretsOrContent() {
        val secret = "MARKER-secret-Zq8w-plum"
        val h = SessionHarness()
        h.start(secret = secret)
        h.socket.ready(1)
        val filters = FilterSnapshot("com.notificationmirror.app", setOf("com.marker.pkg"))
        val r = raw(key = "MARKER-key-77", pkg = "com.marker.pkg", appLabel = "MARKER-app-label", title = "MARKER-title-x", text = "MARKER-text-y")
        h.controller.onNotificationPosted(r, NotificationParser.parse(r), filters)
        h.exec.runPending()
        h.controller.onNotificationRemoved(r)
        h.exec.runPending()
        h.socket.fail()
        h.controller.reportListenerError("IllegalStateException")
        h.controller.onNetworkAvailable()
        h.exec.runPending()
        h.socket.ready(2)
        h.controller.stop()
        h.exec.runPending()
        assertEquals(2, h.allEventFrames().size)

        val req = h.rooms.creates.single()
        val master = CryptoEngine.deriveMasterKey(secret, CryptoEngine.base64UrlDecode(req.salt), 1)
        val keys = listOf(master, CryptoEngine.deriveCheckKey(master), CryptoEngine.deriveEventsKey(master))
        val markers = mutableListOf(secret, TEST_TOKEN, "MARKER-key-77", "com.marker.pkg", "MARKER-app-label", "MARKER-title-x", "MARKER-text-y")
        val encodings =
            markers.flatMap { m ->
                val b = m.toByteArray(Charsets.UTF_8)
                listOf(m, hex(b), java.util.Base64.getEncoder().encodeToString(b), CryptoEngine.base64UrlEncode(b))
            } + keys.flatMap { listOf(hex(it), CryptoEngine.base64UrlEncode(it), java.util.Base64.getEncoder().encodeToString(it)) }
        assertTrue(h.statuses.size > 5)
        for (s in h.statuses) {
            val text = s.toMap().toString() + s.toString()
            for (e in encodings) assertFalse(text.contains(e, ignoreCase = true), "status leaked a marker encoding")
        }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    // ---------------- State machine unit tests (task 10.10) ----------------

    @Test
    fun happyPathStates() {
        val h = SessionHarness()
        h.start(ttl = 28800)
        assertEquals(
            listOf(SessionState.Deriving, SessionState.CreatingRoom, SessionState.Connecting),
            h.statuses.map { it.state },
        )
        val req = h.rooms.creates.single()
        assertEquals(28800, req.ttlSeconds)
        assertEquals("PBKDF2-HMAC-SHA256", req.kdfAlg)
        assertEquals(16, CryptoEngine.base64UrlDecode(req.salt).size)
        assertEquals(39, CryptoEngine.base64UrlDecode(req.check).size)
        assertEquals(52, req.check.length)
        assertEquals(TEST_CODE to TEST_TOKEN, h.socket.opened)
        h.socket.ready(0)
        val s = h.controller.status
        assertEquals(SessionState.Live, s.state)
        assertEquals("K7M2-Q9XD", s.displayCode)
        assertEquals("https://relay.test/K7M2Q9XD", s.url)
        assertEquals(h.clock.now + 600_000, s.pairingDeadline)
        assertTrue(s.phoneOnline)
    }

    @Test
    fun checkValueDecryptsWithDerivedKey() {
        val h = SessionHarness()
        h.start()
        val req = h.rooms.creates.single()
        val master = CryptoEngine.deriveMasterKey(TEST_SECRET, CryptoEngine.base64UrlDecode(req.salt), 1)
        val wire = CryptoEngine.base64UrlDecode(req.check)
        val pt = CryptoEngine.aesGcmDecrypt(CryptoEngine.deriveCheckKey(master), wire.copyOf(12), CryptoEngine.checkAad(), wire.copyOfRange(12, 39))
        assertTrue(CryptoEngine.isValidCheckPlaintext(pt))
    }

    @Test
    fun secretIsZeroFilled() {
        val h = SessionHarness()
        val secret = TEST_SECRET.toCharArray()
        h.controller.start(secret, 3600)
        h.exec.runPending()
        assertTrue(secret.all { it == '\u0000' })
        val rejected = "short".toCharArray()
        h.controller.start(rejected, 3600) // already running
        assertTrue(rejected.all { it == '\u0000' })
    }

    @Test
    fun startRejectedWhileRunning() {
        val h = SessionHarness()
        h.startLive()
        h.start(ttl = 86400)
        assertEquals(1, h.rooms.creates.size)
        assertEquals(1, h.sockets.size)
        assertEquals(SessionState.Live, h.state)
    }

    @Test
    fun invalidInputsEndWithoutRoom() {
        val h = SessionHarness()
        h.start(ttl = 1234)
        assertEquals(EndReason.CreateFailed, h.controller.status.endReason)
        h.start(secret = "short")
        assertEquals(EndReason.CreateFailed, h.controller.status.endReason)
        assertTrue(h.rooms.creates.isEmpty())
    }

    @Test
    fun cancelBeforeDerivation() {
        val h = SessionHarness()
        h.controller.start(TEST_SECRET.toCharArray(), 3600)
        h.controller.cancel()
        h.exec.runPending()
        assertEquals(EndReason.Cancelled, h.controller.status.endReason)
        assertTrue(h.rooms.creates.isEmpty())
    }

    @Test
    fun cancelDuringDerivation() {
        lateinit var h: SessionHarness
        val random =
            object : SecureRandomSource by SeededRandom() {
                override fun bytes(count: Int): ByteArray {
                    if (count == 16) h.controller.cancel() // salt is drawn while Deriving
                    return ByteArray(count) { 1 }
                }
            }
        h = SessionHarness(random = random)
        h.start()
        assertEquals(SessionState.Ended, h.state)
        assertEquals(EndReason.Cancelled, h.controller.status.endReason)
        assertTrue(h.rooms.creates.isEmpty())
        assertEquals(SessionState.Deriving, h.statuses.first().state)
    }

    @Test
    fun createFailuresEndSession() {
        val h = SessionHarness()
        h.rooms.next = { CreateRoomResult.RateLimited }
        h.start()
        assertEquals(EndReason.RateLimited, h.controller.status.endReason)
        h.rooms.next = { CreateRoomResult.Failed }
        h.start()
        assertEquals(EndReason.CreateFailed, h.controller.status.endReason)
        assertEquals(2, h.rooms.creates.size, "one POST per start, no retry")
        assertTrue(h.sockets.isEmpty())
    }

    @Test
    fun rejectedUrlIsFailedStart() {
        val h = SessionHarness(roomsProvider = { RoomClient(okhttp3.OkHttpClient(), "http://relay.test") })
        h.start()
        assertEquals(SessionState.Ended, h.state)
        assertEquals(EndReason.CreateFailed, h.controller.status.endReason)
        assertTrue(h.sockets.isEmpty())
    }

    @Test
    fun sendsDirectlyAndQueuesWhileReconnecting() {
        val h = SessionHarness()
        h.startLive()
        h.submit()
        assertEquals(listOf(1L), h.socket.eventFrames.map(::seqOf))
        h.socket.fail()
        h.submit()
        h.submit()
        assertEquals(2, h.controller.queuedFrames)
        h.controller.onNetworkAvailable()
        h.exec.runPending()
        h.socket.ready(1)
        assertEquals(listOf(2L, 3L), h.socket.eventFrames.map(::seqOf))
        assertEquals(0, h.controller.queuedFrames)
    }

    @Test
    fun queueOverflowDropsOldest() {
        val h = SessionHarness()
        h.startLive()
        h.socket.fail()
        repeat(55) { h.submit() }
        assertEquals(50, h.controller.queuedFrames)
        assertEquals(5, h.controller.status.droppedCount)
        h.controller.onNetworkAvailable()
        h.exec.runPending()
        h.socket.ready(0)
        assertEquals((6L..55L).toList(), h.socket.eventFrames.map(::seqOf))
    }

    @Test
    fun failedFlushKeepsRemainingFrames() {
        val h = SessionHarness()
        h.startLive()
        h.socket.fail()
        repeat(3) { h.submit() }
        h.controller.onNetworkAvailable()
        h.exec.runPending()
        h.socket.accept = false
        h.socket.ready(0)
        assertEquals(3, h.controller.queuedFrames)
        assertEquals(0, h.controller.status.droppedCount)
        h.socket.accept = true
        h.submit() // queue not empty: appended, not sent directly
        assertEquals(4, h.controller.queuedFrames)
        assertTrue(h.socket.eventFrames.isEmpty())
    }

    @Test
    fun submitIgnoredOutsideLiveOrReconnecting() {
        val h = SessionHarness()
        h.submit()
        h.start()
        h.submit() // Connecting
        assertNull(h.controller.lastSeqForTest?.takeIf { it > 0 })
        h.socket.ready(0)
        assertEquals(0L, h.controller.lastSeqForTest)
    }

    @Test
    fun rateLimitedCountsAndKeepsSocket() {
        val h = SessionHarness()
        h.startLive()
        h.socket.error("rate_limited")
        h.socket.error("rate_limited")
        assertEquals(2, h.controller.status.droppedCount)
        assertEquals(SessionState.Live, h.state)
        assertFalse(h.socket.closed)
    }

    @Test
    fun ignoredMessages() {
        val h = SessionHarness()
        h.startLive(1)
        val before = h.controller.status
        h.socket.error("viewer_limit")
        h.socket.error("something_new")
        assertEquals(before, h.controller.status)
    }

    @Test
    fun presenceAndPairingCountdown() {
        val h = SessionHarness()
        h.startLive(0)
        assertTrue(h.controller.status.pairingDeadline != null)
        h.socket.presence(1)
        assertEquals(1, h.controller.status.viewers)
        assertNull(h.controller.status.pairingDeadline)
        h.socket.presence(0)
        assertNull(h.controller.status.pairingDeadline, "hidden for the rest of the session")
    }

    @Test
    fun oversizedAndEncryptionFailuresCountOnce() {
        val h = SessionHarness()
        h.startLive()
        val filters = FilterSnapshot("own", setOf("com.example"))
        val huge = raw(key = "k".repeat(9000))
        h.controller.onNotificationPosted(huge, NotificationParser.parse(huge), filters)
        h.exec.runPending()
        assertEquals(1, h.controller.status.droppedCount)
        assertEquals(0L, h.controller.lastSeqForTest)
        h.controller.reportOversized()
        h.exec.runPending()
        assertEquals(2, h.controller.status.droppedCount)
        assertEquals(SessionState.Live, h.state)
    }

    @Test
    fun jsonPingCadence() {
        val h = SessionHarness()
        h.startLive(1)
        h.exec.advance(59_999)
        assertEquals(0, h.socket.pings)
        h.exec.advance(1)
        assertEquals(1, h.socket.pings)
        h.submit()
        h.exec.advance(60_000)
        assertEquals(2, h.socket.pings, "pings regardless of events")
        h.exec.advance(30_000)
        h.socket.fail()
        h.controller.onNetworkAvailable()
        h.exec.runPending()
        h.exec.advance(10_000)
        h.socket.ready(1)
        h.exec.advance(59_000)
        assertEquals(0, h.socket.pings, "restarted from re-entry")
        h.exec.advance(1_000)
        assertEquals(1, h.socket.pings)
        assertEquals(listOf(1L), h.sockets.flatMap { it.eventFrames }.map(::seqOf), "pings carry no seq")
    }

    @Test
    fun quietHourStaysLive() {
        val h = SessionHarness()
        h.startLive(1)
        h.exec.advance(60 * 60_000L)
        assertEquals(SessionState.Live, h.state)
        assertEquals(60, h.socket.pings)
    }

    @Test
    fun rejectedPingIsNotRetried() {
        val h = SessionHarness()
        h.startLive(1)
        h.socket.accept = false
        h.exec.advance(60_000)
        assertEquals(SessionState.Live, h.state)
        h.socket.accept = true
        h.exec.advance(59_000)
        assertEquals(0, h.socket.pings)
        h.exec.advance(1_000)
        assertEquals(1, h.socket.pings)
    }

    @Test
    fun userStopDeletesOnceAndWipes() {
        val h = SessionHarness()
        h.startLive()
        h.socket.fail()
        h.submit()
        h.controller.stop()
        h.controller.stop()
        h.exec.runPending()
        assertEquals(listOf(TEST_CODE to TEST_TOKEN), h.rooms.deletes)
        assertEquals(EndReason.UserStopped, h.controller.status.endReason)
        assertEquals(SessionState.Ended, h.state)
        assertEquals(0, h.controller.queuedFrames)
        assertNull(h.controller.lastSeqForTest)
        h.controller.stop()
        h.exec.runPending()
        assertEquals(1, h.rooms.deletes.size)
        val frames = h.allEventFrames().size
        h.submit()
        assertEquals(frames, h.allEventFrames().size)
        assertTrue(h.sockets.all { it.closed })
    }

    @Test
    fun failedDeleteStillEnds() {
        val h = SessionHarness()
        h.rooms.deleteResult = DeleteResult.Failed
        h.startLive()
        h.controller.stop()
        h.exec.runPending()
        assertEquals(EndReason.UserStopped, h.controller.status.endReason)
        assertEquals(1, h.rooms.deletes.size)
    }

    @Test
    fun noEventSentAfterDisconnectTap() {
        val h = SessionHarness()
        h.startLive()
        h.controller.stop() // tap; executor not yet run
        h.controller.submit(PlainEvent(Kind.POSTED, "i", "p", "a", "t", "x", 0, false))
        h.exec.runPending()
        assertTrue(h.socket.eventFrames.isEmpty())
    }

    @Test
    fun serviceDestroyedAndFgsTimeoutDoNotDelete() {
        for (reason in listOf(EndReason.ServiceDestroyed, EndReason.FgsTimeout)) {
            val h = SessionHarness()
            h.startLive()
            h.controller.stop(reason)
            h.exec.runPending()
            assertEquals(reason, h.controller.status.endReason)
            assertTrue(h.rooms.deletes.isEmpty())
        }
    }

    @Test
    fun newSessionAfterEnded() {
        val h = SessionHarness()
        h.startLive()
        h.controller.stop()
        h.exec.runPending()
        h.startLive()
        assertEquals(2, h.rooms.creates.size)
        assertNotEquals(h.rooms.creates[0].salt, h.rooms.creates[1].salt)
        assertEquals(0, h.controller.status.droppedCount)
        assertNull(h.controller.status.endReason)
    }

    @Test
    fun listenerWarningAndErrorsInStatus() {
        val h = SessionHarness()
        h.startLive()
        h.controller.setListenerWarning("Notification access lost")
        h.controller.reportListenerError("NullPointerException")
        h.exec.runPending()
        assertEquals("Notification access lost", h.controller.status.listenerWarning)
        assertEquals("NullPointerException", h.controller.status.lastListenerError)
        assertEquals(SessionState.Live, h.state)
        h.controller.setListenerWarning(null)
        h.exec.runPending()
        assertNull(h.controller.status.listenerWarning)
    }

    @Test
    fun oneSnapshotPerChange() {
        val h = SessionHarness()
        h.startLive(0)
        val n = h.statuses.size
        h.submit() // only lastEventAt changes
        assertEquals(n, h.statuses.size)
        h.socket.presence(0) // nothing changed
        assertEquals(n, h.statuses.size)
        h.socket.presence(2)
        assertEquals(n + 1, h.statuses.size)
    }
}
