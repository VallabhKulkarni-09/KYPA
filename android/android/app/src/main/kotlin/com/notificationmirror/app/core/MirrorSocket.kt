package com.notificationmirror.app.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/** One host WebSocket connection. Single use: a reconnect creates a new instance. */
interface HostSocket {
    interface Listener {
        fun onReady(viewers: Int)

        fun onPresence(phoneOnline: Boolean, viewers: Int)

        fun onClosedByServer(reason: String)

        fun onServerError(code: String)

        /** Reported at most once per connection, never after a server `closed` or ending `error`. */
        fun onTransportFailure()
    }

    fun open(code: String, hostToken: String)

    /** False when the socket is not open or the frame was not accepted. */
    fun send(text: String): Boolean

    fun close()
}

fun interface HostSocketFactory {
    fun create(listener: HostSocket.Listener): HostSocket
}

/** OkHttp WebSocket client for `/ws` with role `host`. */
class MirrorSocket private constructor(
    private val client: OkHttpClient,
    private val url: String,
    private val listener: HostSocket.Listener,
) : HostSocket {
    private val lock = Any()
    private var ws: WebSocket? = null
    private var isOpen = false
    private var serverEnded = false
    private var closedByUs = false
    private var failureReported = false

    override fun open(code: String, hostToken: String) {
        val request = Request.Builder().url(url).build() // OkHttp maps ws/wss to http/https itself
        val hello = Wire.hello(code, hostToken)
        synchronized(lock) {
            check(ws == null) { "socket already opened" }
            ws =
                client.newWebSocket(
                    request,
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            synchronized(lock) {
                                if (closedByUs) return
                                isOpen = true
                            }
                            webSocket.send(hello)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            handle(webSocket, text)
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            synchronized(lock) { isOpen = false }
                            webSocket.close(1000, null)
                            reportFailureIfUnexpected()
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            synchronized(lock) { isOpen = false }
                            reportFailureIfUnexpected()
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            synchronized(lock) { isOpen = false }
                            reportFailureIfUnexpected()
                        }
                    },
                )
        }
    }

    private fun handle(webSocket: WebSocket, text: String) {
        synchronized(lock) { if (closedByUs) return }
        when (val m = Wire.parseServerMessage(text)) {
            is ServerMessage.Ready -> listener.onReady(m.viewers)
            is ServerMessage.Presence -> listener.onPresence(m.phoneOnline, m.viewers)
            ServerMessage.Ping -> webSocket.send(Wire.pong()) // exactly one pong (Req 13.3)
            is ServerMessage.Closed -> {
                synchronized(lock) { serverEnded = true }
                listener.onClosedByServer(m.reason)
            }
            is ServerMessage.Error -> {
                if (m.code in Wire.SESSION_ENDING_ERRORS) synchronized(lock) { serverEnded = true }
                listener.onServerError(m.code)
            }
            ServerMessage.Pong, ServerMessage.Event, is ServerMessage.Unknown, ServerMessage.Malformed -> Unit
        }
    }

    private fun reportFailureIfUnexpected() {
        synchronized(lock) {
            if (serverEnded || closedByUs || failureReported) return
            failureReported = true
        }
        listener.onTransportFailure()
    }

    override fun send(text: String): Boolean {
        val socket =
            synchronized(lock) {
                if (!isOpen || closedByUs) return false
                ws
            } ?: return false
        return socket.send(text)
    }

    override fun close() {
        val socket =
            synchronized(lock) {
                closedByUs = true
                isOpen = false
                ws
            }
        socket?.let { if (!it.close(1000, null)) it.cancel() }
    }

    companion object {
        const val TRANSPORT_PING_MS = 25_000L

        /** Production factory: `wss://` only (Req 18.2). Fails at construction for any other URL. */
        fun factory(client: OkHttpClient, wsUrl: String): HostSocketFactory {
            checkUrl(wsUrl, "wss", loopbackOnly = false)
            return build(client, wsUrl)
        }

        /** JVM integration tests only: `ws://127.0.0.1[:port]/ws` (Req 18.7). */
        fun factoryForLoopbackTest(client: OkHttpClient, wsUrl: String): HostSocketFactory {
            checkUrl(wsUrl, "ws", loopbackOnly = true)
            return build(client, wsUrl)
        }

        private fun build(client: OkHttpClient, wsUrl: String): HostSocketFactory {
            // OkHttp fails the socket when a ping is not answered before the next ping
            // (RealWebSocket.writePingFrame, OkHttp 5.5.1), which gives Req 14.6.
            val wsClient = client.newBuilder().pingInterval(TRANSPORT_PING_MS, TimeUnit.MILLISECONDS).build()
            return HostSocketFactory { listener -> MirrorSocket(wsClient, wsUrl, listener) }
        }
    }
}
