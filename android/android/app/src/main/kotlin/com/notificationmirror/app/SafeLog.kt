package com.notificationmirror.app

import android.util.Log

/**
 * The only logging entry point (Req 17.4, 17.5). It takes event names (constants written in
 * code), exception class names and at most the first 2 characters of a room code. There is
 * deliberately no overload that accepts notification content, secrets, keys or tokens.
 */
object SafeLog {
    private const val TAG = "NotificationMirror"

    /** [event] must be a fixed string from the source code, never runtime data. */
    fun event(event: String) {
        Log.i(TAG, event)
    }

    /** Logs only the exception class name: no message, no stack trace (Req 17.5). */
    fun error(where: String, t: Throwable) {
        Log.w(TAG, "$where failed: ${t.javaClass.simpleName}")
    }

    fun codePrefix(code: String?): String = code?.take(2)?.let { "$it…" } ?: "-"
}
