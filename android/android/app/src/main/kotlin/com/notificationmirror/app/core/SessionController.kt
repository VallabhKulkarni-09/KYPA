package com.notificationmirror.app.core

import nm.crypto.CryptoEngine

/**
 * Phone-side session state machine, encryption and outbound queue (design §SessionController).
 *
 * Every state change, encryption and send runs on [executor] (Req 11.9). Public methods may
 * be called from any thread; they only set volatile flags and post work. One controller
 * runs one session at a time; a later [start] from Ended starts a fresh room.
 */
class SessionController(
    private val roomsProvider: () -> RoomApi,
    private val socketsProvider: () -> HostSocketFactory,
    private val clock: Clock,
    private val random: SecureRandomSource,
    private val executor: SerialExecutor,
    private val onStatus: (StatusSnapshot) -> Unit,
    private val config: SessionConfig = SessionConfig(),
    /** Viewer page base, e.g. `https://relay.example.org`; the status URL is `<base>/<code>`. */
    private val viewerBaseUrl: String = "",
    private val aead: AeadEncrypt = DefaultAead,
) {
    private class Room(
        val code: String,
        val hostToken: String,
        val expiresAt: Long,
        val pairingDeadline: Long,
        val encryptor: EventEncryptor,
    )

    // ---- Cross-thread flags ----
    @Volatile private var startPending = false

    /** Set by [cancel] or [stop]; read at the start-path checkpoints and on every send. */
    @Volatile private var pendingStop: EndReason? = null

    @Volatile var status: StatusSnapshot = StatusSnapshot.IDLE
        private set

    // ---- Executor-confined state ----
    private var state = SessionState.Idle
    private var rooms: RoomApi? = null
    private var sockets: HostSocketFactory? = null
    private var room: Room? = null
    private var socket: HostSocket? = null
    private var socketGen = 0
    private val queue = ArrayDeque<String>()
    private val sentKeys = SentKeys(config.sentKeysCapacity)
    private var dropped = 0
    private var viewers = 0
    private var viewerSeen = false
    private var reconnectAttempt = 0
    private var graceDeadline: Long? = null
    private var reconnectTask: Cancellable? = null
    private var graceTask: Cancellable? = null
    private var pingTask: Cancellable? = null
    private var endReason: EndReason? = null
    private var lastEventAt: Long? = null
    private var deleteSent = false
    private var listenerWarning: String? = null
    private var lastListenerError: String? = null

    // ================= Public API (any thread) =================

    /** Starts a session. The caller hands over [secret]; it is zero-filled on every path. */
    fun start(secret: CharArray, ttlSeconds: Int) {
        val current = status.state
        if (startPending || (current != SessionState.Idle && current != SessionState.Ended)) {
            secret.fill('\u0000')
            return
        }
        startPending = true
        pendingStop = null
        post { startOnExecutor(secret, ttlSeconds) }
    }

    /** Cancel during Deriving (Req 4.8). Ignored in other states. */
    fun cancel() {
        val s = status.state
        if (startPending || s == SessionState.Deriving) {
            if (pendingStop == null) pendingStop = EndReason.Cancelled
        }
    }

    /** Ends the session. [EndReason.UserStopped] also deletes the room on the relay. */
    fun stop(reason: EndReason = EndReason.UserStopped) {
        if (pendingStop == null || reason != EndReason.UserStopped) pendingStop = reason
        post { stopOnExecutor(reason) }
    }

    fun submit(event: PlainEvent) = post { submitOnExecutor(event) }

    /** Listener path: filter and send on the executor, so Sent_Keys is never shared across threads. */
    fun onNotificationPosted(raw: RawNotification, parsed: ParsedNotification, filters: FilterSnapshot) =
        post {
            if (!isMirroring()) return@post
            when (val d = EventFilter.decidePosted(raw, parsed, filters, sentKeys, clock.nowMs(), config)) {
                is Decision.Send -> submitOnExecutor(d.event)
                Decision.Oversized -> reportOversizedOnExecutor()
                is Decision.Skip -> Unit
            }
        }

    fun onNotificationRemoved(raw: RawNotification) =
        post {
            if (!isMirroring()) return@post
            when (val d = EventFilter.decideRemoved(raw, sentKeys, clock.nowMs(), config)) {
                is Decision.Send -> submitOnExecutor(d.event)
                Decision.Oversized -> reportOversizedOnExecutor()
                is Decision.Skip -> Unit
            }
        }

    /** An event the builder rejected as too large: one drop (Req 8.6). */
    fun reportOversized() = post { reportOversizedOnExecutor() }

    fun onNetworkAvailable() =
        post {
            if (state != SessionState.Reconnecting) return@post
            reconnectTask?.cancel()
            reconnectTask = null
            connect()
        }

    /** Listener exception: class name only (Req 19.2). */
    fun reportListenerError(className: String) =
        post {
            lastListenerError = className
            publish()
        }

    fun setListenerWarning(warning: String?) =
        post {
            listenerWarning = warning
            publish()
        }

    /** True while notifications should be read at all (Req 7.11). Cheap volatile read. */
    fun isMirroringNow(): Boolean {
        val s = status.state
        return (s == SessionState.Live || s == SessionState.Reconnecting) && pendingStop == null
    }

    // ================= Start path =================

    private fun startOnExecutor(secret: CharArray, ttlSeconds: Int) {
        var master: ByteArray? = null
        var eventsKey: ByteArray? = null
        var checkKey: ByteArray? = null
        try {
            if (state != SessionState.Idle && state != SessionState.Ended) return
            resetForNewSession()
            startPending = false
            // Defensive re-check; the plugin already rejected these (Req 3.4, 2.12).
            if (ttlSeconds !in config.allowedTtls || SecretPolicy.validate(secret) != SecretCheck.Ok) {
                return end(EndReason.CreateFailed)
            }
            val api: RoomApi
            val factory: HostSocketFactory
            try {
                api = roomsProvider()
                factory = socketsProvider()
            } catch (_: Exception) {
                return end(EndReason.CreateFailed) // rejected relay URL (Req 18.3)
            }
            rooms = api
            sockets = factory

            setState(SessionState.Deriving)
            pendingStop?.let { return end(it) }
            val salt = random.bytes(16)
            master = CryptoEngine.deriveMasterKey(String(secret), salt, config.iterations)
            pendingStop?.let { return end(it) }
            checkKey = CryptoEngine.deriveCheckKey(master)
            eventsKey = CryptoEngine.deriveEventsKey(master)
            val checkNonce = random.bytes(CryptoEngine.CHECK_NONCE_BYTES)
            val checkCt =
                CryptoEngine.aesGcmEncrypt(
                    checkKey,
                    checkNonce,
                    CryptoEngine.checkAad(),
                    CryptoEngine.CHECK_PLAINTEXT.toByteArray(Charsets.UTF_8),
                )
            val check = CryptoEngine.base64UrlEncode(CryptoEngine.checkWire(checkNonce, checkCt))
            checkKey.fill(0)
            checkKey = null
            pendingStop?.let { return end(it) }

            setState(SessionState.CreatingRoom)
            val result =
                api.create(
                    CreateRoomRequest(
                        kdfAlg = CryptoEngine.KDF_ALG,
                        iterations = config.iterations,
                        salt = CryptoEngine.base64UrlEncode(salt),
                        check = check,
                        ttlSeconds = ttlSeconds,
                    ),
                )
            when (result) {
                is CreateRoomResult.Ok -> {
                    val created = result.response
                    val stopNow = pendingStop
                    if (stopNow != null) {
                        // Stopped while the POST was in flight: remove the room we just made.
                        if (stopNow == EndReason.UserStopped || stopNow == EndReason.Cancelled) {
                            deleteSent = true
                            api.delete(created.code, created.hostToken)
                        }
                        return end(stopNow)
                    }
                    val key = eventsKey
                    eventsKey = null // ownership moves to the encryptor
                    room =
                        Room(
                            code = created.code,
                            hostToken = created.hostToken,
                            expiresAt = created.expiresAt,
                            pairingDeadline = clock.nowMs() + config.pairingWindowMs,
                            encryptor = EventEncryptor(created.code, key, random.bytes(4), aead, maxPlaintextBytes = config.maxPlaintextBytes),
                        )
                    setState(SessionState.Connecting)
                    connect()
                }
                CreateRoomResult.RateLimited -> end(EndReason.RateLimited)
                CreateRoomResult.Failed -> end(EndReason.CreateFailed)
            }
        } finally {
            master?.fill(0)
            checkKey?.fill(0)
            eventsKey?.fill(0)
            secret.fill('\u0000')
            startPending = false
        }
    }

    private fun resetForNewSession() {
        room = null
        socket = null
        queue.clear()
        sentKeys.clear()
        dropped = 0
        viewers = 0
        viewerSeen = false
        reconnectAttempt = 0
        graceDeadline = null
        endReason = null
        lastEventAt = null
        deleteSent = false
        lastListenerError = null
    }

    // ================= Connection =================

    private fun connect() {
        val r = room ?: return
        val factory = sockets ?: return
        socket?.close()
        val gen = ++socketGen
        val s = factory.create(listenerFor(gen))
        socket = s
        try {
            s.open(r.code, r.hostToken)
        } catch (_: Exception) {
            onTransportFailure(gen)
        }
    }

    private fun listenerFor(gen: Int) =
        object : HostSocket.Listener {
            override fun onReady(viewers: Int) = onSocket(gen) { handleReady(viewers) }

            override fun onPresence(phoneOnline: Boolean, viewers: Int) = onSocket(gen) { handlePresence(viewers) }

            override fun onClosedByServer(reason: String) = onSocket(gen) { end(Wire.closedReason(reason)) }

            override fun onServerError(code: String) = onSocket(gen) { handleError(code) }

            override fun onTransportFailure() = onSocket(gen) { onTransportFailure(gen) }
        }

    /** Hops onto the executor and drops callbacks from stale sockets or after Ended (Req 13.12). */
    private fun onSocket(gen: Int, block: () -> Unit) =
        post {
            if (gen == socketGen && state != SessionState.Ended) block()
        }

    private fun handleReady(viewerCount: Int) {
        if (state != SessionState.Connecting && state != SessionState.Reconnecting && state != SessionState.Live) return
        state = SessionState.Live
        setViewers(viewerCount)
        reconnectAttempt = 0
        graceDeadline = null
        reconnectTask?.cancel()
        reconnectTask = null
        graceTask?.cancel()
        graceTask = null
        flush()
        startPing()
        publish()
    }

    private fun handlePresence(viewerCount: Int) {
        setViewers(viewerCount)
        publish()
    }

    private fun setViewers(count: Int) {
        viewers = count.coerceIn(0, 3)
        if (viewers > 0) viewerSeen = true
    }

    private fun handleError(code: String) {
        if (code == "rate_limited") {
            dropped++ // the relay rejected one frame; never resent (Req 11.10)
            publish()
            return
        }
        val reason = Wire.SESSION_ENDING_ERRORS[code] ?: return // other codes ignored (Req 13.11)
        end(reason)
    }

    private fun onTransportFailure(gen: Int) {
        if (gen != socketGen) return
        if (state != SessionState.Connecting && state != SessionState.Live && state != SessionState.Reconnecting) return
        socket?.close()
        socket = null
        socketGen++
        stopPing()
        val now = clock.nowMs()
        if (graceDeadline == null) {
            val deadline = now + config.localGraceMs
            graceDeadline = deadline
            graceTask?.cancel()
            graceTask =
                executor.schedule(deadline - now) {
                    guarded {
                        if (state == SessionState.Reconnecting && graceDeadline == deadline) end(EndReason.PhoneOfflineTooLong)
                    }
                }
        }
        state = SessionState.Reconnecting
        scheduleReconnect()
        publish()
    }

    private fun scheduleReconnect() {
        val deadline = graceDeadline ?: return
        val now = clock.nowMs()
        if (now >= deadline) return end(EndReason.PhoneOfflineTooLong)
        reconnectAttempt++
        val delay =
            minOf(
                Backoff.delay(reconnectAttempt, config.backoffBaseMs, config.backoffCapMs, random),
                deadline - now,
            )
        reconnectTask?.cancel()
        reconnectTask =
            executor.schedule(delay) {
                guarded {
                    if (state == SessionState.Reconnecting) {
                        reconnectTask = null
                        connect()
                    }
                }
            }
    }

    private fun startPing() {
        stopPing()
        val gen = socketGen
        fun scheduleNext() {
            pingTask =
                executor.schedule(config.jsonPingIntervalMs) {
                    guarded {
                        if (state == SessionState.Live && gen == socketGen) {
                            socket?.send(Wire.ping()) // not queued, not retried (Req 14.4)
                            scheduleNext()
                        }
                    }
                }
        }
        scheduleNext()
    }

    private fun stopPing() {
        pingTask?.cancel()
        pingTask = null
    }

    // ================= Send path =================

    private fun isMirroring(): Boolean =
        (state == SessionState.Live || state == SessionState.Reconnecting) && pendingStop == null

    private fun submitOnExecutor(event: PlainEvent) {
        if (!isMirroring()) return // Req 11.8, 15.6
        val r = room ?: return
        val envelope =
            try {
                r.encryptor.encrypt(event)
            } catch (_: Exception) {
                dropped++ // Req 9.6; no content in status
                publish()
                return
            }
        val frame = Wire.eventFrame(envelope)
        if (state == SessionState.Live && queue.isEmpty() && socket?.send(frame) == true) {
            lastEventAt = clock.nowMs()
            return
        }
        queue.addLast(frame)
        var overflow = 0
        while (queue.size > config.queueMaxFrames) {
            queue.removeFirst()
            overflow++
        }
        if (overflow > 0) {
            dropped += overflow
            publish()
        }
    }

    private fun flush() {
        while (queue.isNotEmpty() && pendingStop == null) {
            val s = socket ?: return
            if (!s.send(queue.first())) return // keep the rest in seq order (Req 11.6)
            queue.removeFirst()
            lastEventAt = clock.nowMs()
        }
    }

    private fun reportOversizedOnExecutor() {
        if (!isMirroring()) return
        dropped++
        publish()
    }

    // ================= Stop and end =================

    private fun stopOnExecutor(reason: EndReason) {
        if (state == SessionState.Ended || state == SessionState.Idle) return
        val r = room
        if (reason == EndReason.UserStopped && r != null && !deleteSent) {
            deleteSent = true
            rooms?.delete(r.code, r.hostToken) // 204/404/failure all end the session (Req 15.2, 15.3)
        }
        end(reason)
    }

    private fun end(reason: EndReason) {
        if (state == SessionState.Ended) return
        reconnectTask?.cancel()
        graceTask?.cancel()
        stopPing()
        reconnectTask = null
        graceTask = null
        socket?.close()
        socket = null
        socketGen++
        room?.encryptor?.destroy()
        room = null // drops the host token
        queue.clear()
        sentKeys.clear()
        viewers = 0
        graceDeadline = null
        reconnectAttempt = 0
        state = SessionState.Ended
        endReason = reason
        publish()
    }

    // ================= Status =================

    private fun setState(s: SessionState) {
        state = s
        publish()
    }

    private fun snapshot(): StatusSnapshot {
        val r = room
        return StatusSnapshot(
            state = state,
            code = r?.code,
            url = r?.let { if (viewerBaseUrl.isEmpty()) null else "${viewerBaseUrl.trimEnd('/')}/${it.code}" },
            viewers = viewers,
            phoneOnline = state == SessionState.Live,
            expiresAt = r?.expiresAt,
            pairingDeadline = if (r != null && !viewerSeen) r.pairingDeadline else null,
            reconnectAttempt = if (state == SessionState.Reconnecting) reconnectAttempt else null,
            endReason = if (state == SessionState.Ended) endReason else null,
            lastEventAt = lastEventAt,
            droppedCount = dropped,
            listenerWarning = listenerWarning,
            lastListenerError = lastListenerError,
        )
    }

    /** Emits only when a reported value other than lastEventAt changed (Req 5.8). */
    private fun publish() {
        val next = snapshot()
        val previous = status
        status = next
        if (next.copy(lastEventAt = null) != previous.copy(lastEventAt = null)) onStatus(next)
    }

    private fun post(block: () -> Unit) = executor.execute { guarded(block) }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            // A bug must not leave keys alive or the session half-open.
            try {
                end(EndReason.InternalError)
            } catch (_: Exception) {
                // nothing more to do
            }
        }
    }

    /** Test hooks (JVM tests only). */
    internal val queuedFrames: Int
        get() = queue.size

    internal val lastSeqForTest: Long?
        get() = room?.encryptor?.lastSeq
}
