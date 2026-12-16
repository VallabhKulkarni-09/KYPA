package com.notificationmirror.capturetest

import android.os.Handler
import android.os.Looper

/**
 * In-memory-only diagnostics log for the capture test.
 *
 * Notification text never leaves this process, is never written to disk and is
 * never sent to Android's Log. Entries are dropped when the process dies.
 */
object CaptureLog {
    enum class Kind { CONNECTED, DISCONNECTED, POSTED, REMOVED, NOTE }

    data class Entry(
        val id: Long,
        val timeMs: Long,
        val kind: Kind,
        val headline: String,
        val details: List<String>,
        val hiddenCandidate: Boolean,
        val wouldSkip: Boolean,
    )

    private const val MAX_ENTRIES = 50

    private val mainHandler = Handler(Looper.getMainLooper())
    private val entries = ArrayDeque<Entry>()
    private val listeners = mutableSetOf<() -> Unit>()
    private var nextId = 1L

    @Volatile
    var connected: Boolean? = null
        private set

    fun setConnected(value: Boolean?) {
        connected = value
    }

    fun add(
        kind: Kind,
        headline: String,
        details: List<String>,
        hiddenCandidate: Boolean = false,
        wouldSkip: Boolean = false,
    ) {
        synchronized(this) {
            entries.addLast(
                Entry(
                    id = nextId++,
                    timeMs = System.currentTimeMillis(),
                    kind = kind,
                    headline = headline,
                    details = details,
                    hiddenCandidate = hiddenCandidate,
                    wouldSkip = wouldSkip,
                ),
            )
            while (entries.size > MAX_ENTRIES) {
                entries.removeFirst()
            }
        }
        notifyListeners()
    }

    fun snapshot(): List<Entry> = synchronized(this) { entries.toList() }

    fun clear() {
        synchronized(this) { entries.clear() }
        notifyListeners()
    }

    fun addListener(listener: () -> Unit) {
        synchronized(this) { listeners.add(listener) }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(this) { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        val current = synchronized(this) { listeners.toList() }
        mainHandler.post { current.forEach { it() } }
    }
}
