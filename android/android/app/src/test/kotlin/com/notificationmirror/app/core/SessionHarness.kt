package com.notificationmirror.app.core

import org.json.JSONObject

const val TEST_SECRET = "river-plum-quiet-north"
const val TEST_CODE = "K7M2Q9XD"
const val TEST_TOKEN = "host-token-marker-QzX9"

class FakeRooms(var next: () -> CreateRoomResult = { CreateRoomResult.Ok(CreateRoomResponse(TEST_CODE, TEST_TOKEN, 1_765_900_000_000L)) }) : RoomApi {
    val creates = mutableListOf<CreateRoomRequest>()
    val deletes = mutableListOf<Pair<String, String>>()
    var deleteResult = DeleteResult.Ok

    override fun create(req: CreateRoomRequest): CreateRoomResult {
        creates += req
        return next()
    }

    override fun delete(code: String, hostToken: String): DeleteResult {
        deletes += code to hostToken
        return deleteResult
    }
}

class FakeSocket(val listener: HostSocket.Listener, private val exec: FakeExecutor) : HostSocket {
    var opened: Pair<String, String>? = null
    var closed = false
    var accept = true
    val sent = mutableListOf<String>()

    override fun open(code: String, hostToken: String) {
        opened = code to hostToken
    }

    override fun send(text: String): Boolean {
        if (closed || opened == null || !accept) return false
        sent += text
        return true
    }

    override fun close() {
        closed = true
    }

    fun ready(viewers: Int = 0) = deliver { listener.onReady(viewers) }

    fun presence(viewers: Int) = deliver { listener.onPresence(true, viewers) }

    fun closedByServer(reason: String) = deliver { listener.onClosedByServer(reason) }

    fun error(code: String) = deliver { listener.onServerError(code) }

    fun fail() = deliver { listener.onTransportFailure() }

    private fun deliver(block: () -> Unit) {
        block()
        exec.runPending()
    }

    val eventFrames: List<String> get() = sent.filter { it.contains("\"type\":\"event\"") }
    val pings: Int get() = sent.count { it == Wire.ping() }
}

fun seqOf(frame: String): Long = JSONObject(frame).getJSONObject("envelope").getLong("seq")

class SessionHarness(
    val config: SessionConfig = SessionConfig(iterations = 1),
    random: SecureRandomSource = SeededRandom(7),
    val rooms: FakeRooms = FakeRooms(),
    roomsProvider: (() -> RoomApi)? = null,
    aead: AeadEncrypt = DefaultAead,
) {
    val clock = FakeClock()
    val exec = FakeExecutor(clock)
    val sockets = mutableListOf<FakeSocket>()
    val statuses = mutableListOf<StatusSnapshot>()
    var endedAt: Long? = null
    val controller =
        SessionController(
            roomsProvider = roomsProvider ?: { rooms },
            socketsProvider = { HostSocketFactory { l -> FakeSocket(l, exec).also { sockets += it } } },
            clock = clock,
            random = random,
            executor = exec,
            onStatus = {
                statuses += it
                if (it.state == SessionState.Ended && endedAt == null) endedAt = clock.now
            },
            config = config,
            viewerBaseUrl = "https://relay.test",
            aead = aead,
        )

    val socket: FakeSocket get() = sockets.last()
    val state: SessionState get() = controller.status.state

    fun start(ttl: Int = 3600, secret: String = TEST_SECRET) {
        controller.start(secret.toCharArray(), ttl)
        exec.runPending()
    }

    fun startLive(viewers: Int = 0) {
        start()
        socket.ready(viewers)
        check(state == SessionState.Live)
    }

    fun submit(text: String = "hello") {
        controller.submit(PlainEvent(Kind.POSTED, "id", "com.example", "App", "T", text, clock.now, false))
        exec.runPending()
    }

    fun allEventFrames(): List<String> = sockets.flatMap { it.eventFrames }
}
