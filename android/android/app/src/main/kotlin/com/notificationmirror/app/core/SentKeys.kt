package com.notificationmirror.app.core

/**
 * Per-session bounded LRU of notification keys already sent (Req 10.6). "Use" is the most
 * recent posted or updated event. Stores keys only. Used on the session executor only.
 */
class SentKeys(private val capacity: Int = 1_000) {
    private val keys = LinkedHashSet<String>()

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    val size: Int
        get() = keys.size

    operator fun contains(key: String): Boolean = key in keys

    /** Marks [key] as most recently used, evicting the least recently used key if full. */
    fun touchOrAdd(key: String) {
        if (!keys.remove(key) && keys.size >= capacity) {
            val eldest = keys.iterator()
            eldest.next()
            eldest.remove()
        }
        keys.add(key)
    }

    /** Returns true if the key was present. */
    fun remove(key: String): Boolean = keys.remove(key)

    fun clear() {
        keys.clear()
    }

    /** Keys from least to most recently used; for tests. */
    fun snapshot(): List<String> = keys.toList()
}
