package com.notificationmirror.app

import android.content.Context
import com.notificationmirror.app.core.JcaRandom
import com.notificationmirror.app.core.MirrorSocket
import com.notificationmirror.app.core.RoomClient
import com.notificationmirror.app.core.SessionController
import com.notificationmirror.app.core.StatusSnapshot
import com.notificationmirror.app.core.SystemClock
import com.notificationmirror.app.core.ThreadSerialExecutor
import okhttp3.OkHttpClient
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

/**
 * In-memory process singleton shared by the plugin, the foreground service and the listener
 * (same process, no IPC). Nothing here is persisted, so process death returns to Idle with
 * no old code (Req 16.6).
 */
object SessionRegistry {
    /** Secret handed from the plugin to the service in memory, never through an Intent (Req 16.7). */
    class PendingStart(val secret: CharArray, val ttlSeconds: Int)

    private val pending = AtomicReference<PendingStart?>(null)
    private val statusListeners = CopyOnWriteArraySet<(StatusSnapshot) -> Unit>()

    @Volatile private var controllerInstance: SessionController? = null

    @Volatile var listenerConnected: Boolean = false

    /** Test hook for the instrumented listener test: package and key only, never content. */
    @Volatile var deliveryObserver: ((pkg: String, key: String) -> Unit)? = null

    val status: StatusSnapshot
        get() = controllerInstance?.status ?: StatusSnapshot.IDLE

    fun controller(context: Context): SessionController =
        controllerInstance ?: synchronized(this) {
            controllerInstance ?: build(context.applicationContext).also { controllerInstance = it }
        }

    fun existingController(): SessionController? = controllerInstance

    /** The controller only while notifications should be read (Req 7.11, 19.7). */
    fun activeController(): SessionController? = controllerInstance?.takeIf { it.isMirroringNow() }

    fun putPendingStart(secret: CharArray, ttlSeconds: Int): Boolean {
        val ok = pending.compareAndSet(null, PendingStart(secret, ttlSeconds))
        if (!ok) secret.fill('\u0000')
        return ok
    }

    fun takePendingStart(): PendingStart? = pending.getAndSet(null)

    fun hasPendingStart(): Boolean = pending.get() != null

    fun addStatusListener(l: (StatusSnapshot) -> Unit) {
        statusListeners += l
    }

    fun removeStatusListener(l: (StatusSnapshot) -> Unit) {
        statusListeners -= l
    }

    private fun build(app: Context): SessionController {
        val http = OkHttpClient()
        return SessionController(
            // Constructed per start, so a rejected URL is a failed start, not a crash (Req 18.3).
            roomsProvider = { RoomClient(http, BuildConfig.RELAY_HTTPS_URL) },
            socketsProvider = { MirrorSocket.factory(http, BuildConfig.RELAY_WSS_URL) },
            clock = SystemClock,
            random = JcaRandom(),
            executor = ThreadSerialExecutor(),
            onStatus = { s -> statusListeners.forEach { it(s) } },
            viewerBaseUrl = BuildConfig.RELAY_HTTPS_URL,
        )
    }
}
