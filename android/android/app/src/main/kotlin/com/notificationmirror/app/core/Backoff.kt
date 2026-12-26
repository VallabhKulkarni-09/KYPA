package com.notificationmirror.app.core

object Backoff {
    /** Upper bound min(cap, base * 2^(attempt-1)), with the exponent clamped. */
    fun upperBound(attempt: Int, baseMs: Long, capMs: Long): Long {
        require(attempt >= 1) { "attempt starts at 1" }
        require(baseMs >= 0 && capMs >= 0) { "negative backoff" }
        val shift = (attempt - 1).coerceIn(0, 62)
        return if (baseMs > (capMs ushr shift)) capMs else minOf(capMs, baseMs shl shift)
    }

    /** "Full jitter": uniform in [0, min(cap, base * 2^(attempt-1))] (Req 12.2). */
    fun delay(attempt: Int, baseMs: Long, capMs: Long, random: SecureRandomSource): Long =
        random.nextLong(0, upperBound(attempt, baseMs, capMs) + 1)
}
