package com.notificationmirror.app.core

import nm.crypto.CryptoEngine
import java.security.SecureRandom
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

// Pure Kotlin: nothing in core/ may import android.*.

/**
 * Snapshot of one Android notification, built in MirrorListenerService. Never logged and
 * never persisted.
 */
data class RawNotification(
    val key: String,
    val pkg: String,
    val appLabel: String?,
    val postTime: Long,
    val isOngoing: Boolean,
    val isGroupSummary: Boolean,
    val isForegroundService: Boolean,
    val title: String?,
    val titleBig: String?,
    val conversationTitle: String?,
    val text: String?,
    val bigText: String?,
    val subText: String?,
    val textLines: List<String?>?,
    val lastMessage: MessageSnippet?,
    val rankingSuspended: Boolean?,
) {
    // Keep notification content out of accidental string conversions (logs, exceptions).
    override fun toString(): String = "RawNotification(<redacted>)"
}

data class MessageSnippet(val sender: String?, val text: String?) {
    override fun toString(): String = "MessageSnippet(<redacted>)"
}

data class ParsedNotification(val title: String, val text: String, val contentHidden: Boolean) {
    override fun toString(): String = "ParsedNotification(hidden=$contentHidden)"

    companion object {
        val EMPTY = ParsedNotification("", "", false)
    }
}

enum class Kind(val wire: String) {
    POSTED("posted"),
    UPDATED("updated"),
    REMOVED("removed");

    companion object {
        fun fromWire(value: String): Kind = entries.first { it.wire == value }
    }
}

/** Plaintext JSON object of protocol §2.5. */
data class PlainEvent(
    val kind: Kind,
    val id: String,
    val pkg: String,
    val app: String,
    val title: String,
    val text: String,
    val ts: Long,
    val hidden: Boolean,
) {
    override fun toString(): String = "PlainEvent(kind=${kind.wire}, hidden=$hidden)"
}

data class Envelope(val v: Int = 1, val seq: Long, val nonce: String, val ct: String)

data class FilterSnapshot(
    val ownPackage: String,
    val allowed: Set<String>,
    val hiddenPackages: Set<String> = emptySet(),
)

enum class SkipReason { OWN, ONGOING, FOREGROUND_SERVICE, GROUP_SUMMARY, NOT_ALLOWED, NOT_SENT_BEFORE }

sealed interface Decision {
    data class Send(val event: PlainEvent) : Decision

    data class Skip(val reason: SkipReason) : Decision

    /** The event does not fit 8192 bytes even with empty title and text (Req 8.6). */
    data object Oversized : Decision
}

data class SessionConfig(
    val iterations: Int = CryptoEngine.DEFAULT_ITERATIONS,
    val allowedTtls: Set<Int> = setOf(3600, 28800, 86400),
    /** Shorter than the relay's phoneGraceMs (120 s). */
    val localGraceMs: Long = 110_000,
    /** OQ-2: JSON ping keeps the room's idle timer alive. */
    val jsonPingIntervalMs: Long = 60_000,
    /** OQ-3: relay pairingWindowMs; the relay does not expose it over the API. */
    val pairingWindowMs: Long = 600_000,
    val queueMaxFrames: Int = 50,
    val maxTitleChars: Int = 200,
    val maxTextChars: Int = 2_000,
    val maxAppChars: Int = 100,
    val maxPlaintextBytes: Int = 8192,
    val sentKeysCapacity: Int = 1_000,
    val backoffBaseMs: Long = 1_000,
    val backoffCapMs: Long = 30_000,
)

enum class EndReason {
    UserStopped,
    Cancelled,
    ServerExpired,
    ServerDisconnected,
    ServerIdle,
    ServerLimit,
    ServerShutdown,
    Replaced,
    Unauthorized,
    InvalidCode,
    PhoneOfflineTooLong,
    CreateFailed,
    RateLimited,
    FgsTimeout,
    ServiceDestroyed,
    InternalError,
}

enum class SessionState(val wire: String) {
    Idle("idle"),
    Deriving("deriving"),
    CreatingRoom("creatingRoom"),
    Connecting("connecting"),
    Live("live"),
    Reconnecting("reconnecting"),
    Ended("ended"),
}

/**
 * Status shown to the UI and the foreground notification. Holds no secret, key, host token
 * or notification content (Req 17.1). The room code is shown to the user by design.
 */
data class StatusSnapshot(
    val state: SessionState,
    val code: String? = null,
    val url: String? = null,
    val viewers: Int = 0,
    val phoneOnline: Boolean = false,
    val expiresAt: Long? = null,
    /** Null once the first viewer has joined (Req 5.4). */
    val pairingDeadline: Long? = null,
    val reconnectAttempt: Int? = null,
    val endReason: EndReason? = null,
    val lastEventAt: Long? = null,
    val droppedCount: Int = 0,
    val listenerWarning: String? = null,
    val lastListenerError: String? = null,
) {
    val displayCode: String?
        get() = code?.let { if (it.length == 8) it.substring(0, 4) + "-" + it.substring(4) else it }

    fun toMap(): Map<String, Any?> =
        mapOf(
            "state" to state.wire,
            "code" to code,
            "displayCode" to displayCode,
            "url" to url,
            "viewers" to viewers,
            "phoneOnline" to phoneOnline,
            "expiresAt" to expiresAt,
            "pairingDeadline" to pairingDeadline,
            "reconnectAttempt" to reconnectAttempt,
            "endReason" to endReason?.name,
            "lastEventAt" to lastEventAt,
            "droppedCount" to droppedCount,
            "listenerWarning" to listenerWarning,
            "lastListenerError" to lastListenerError,
        )

    companion object {
        val IDLE = StatusSnapshot(SessionState.Idle)
    }
}

// ---- Injected seams ----

fun interface Clock {
    fun nowMs(): Long
}

object SystemClock : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
}

interface SecureRandomSource {
    fun bytes(count: Int): ByteArray

    /** Uniform in [from, untilExclusive). */
    fun nextLong(from: Long, untilExclusive: Long): Long

    /** Uniform in [0, bound). */
    fun nextInt(bound: Int): Int
}

class JcaRandom(private val random: SecureRandom = SecureRandom()) : SecureRandomSource {
    override fun bytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    override fun nextLong(from: Long, untilExclusive: Long): Long {
        require(untilExclusive > from) { "empty range" }
        val span = untilExclusive - from
        // Rejection sampling for a uniform value in [0, span).
        val limit = Long.MAX_VALUE - (Long.MAX_VALUE % span)
        while (true) {
            val r = random.nextLong() ushr 1
            if (r < limit) return from + r % span
        }
    }

    override fun nextInt(bound: Int): Int = random.nextInt(bound)
}

fun interface Cancellable {
    fun cancel()
}

interface SerialExecutor {
    fun execute(task: () -> Unit)

    fun schedule(delayMs: Long, task: () -> Unit): Cancellable
}

/** Production executor: one daemon thread, tasks run strictly one after another. */
class ThreadSerialExecutor(name: String = "nm-session") : SerialExecutor {
    private val pool =
        ScheduledThreadPoolExecutor(
            1,
            ThreadFactory { runnable -> Thread(runnable, name).apply { isDaemon = true } },
        ).apply { removeOnCancelPolicy = true }

    override fun execute(task: () -> Unit) {
        pool.execute(task)
    }

    override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
        val future = pool.schedule(task, delayMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        return Cancellable { future.cancel(false) }
    }

    fun shutdown() {
        pool.shutdown()
    }
}

// ---- Code point helpers (never split a surrogate pair) ----

fun String.codePointCount(): Int = codePointCount(0, length)

fun String.takeCodePoints(n: Int): String {
    require(n >= 0) { "n must not be negative" }
    if (codePointCount() <= n) return this
    return substring(0, offsetByCodePoints(0, n))
}
