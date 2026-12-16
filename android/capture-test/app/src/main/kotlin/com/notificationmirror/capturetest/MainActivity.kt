package com.notificationmirror.capturetest

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-screen diagnostics for the capture test. Notification content stays in
 * memory and is never logged or written to disk.
 */
@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var feedContainer: LinearLayout
    private lateinit var scrollView: ScrollView
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val logListener: () -> Unit = { renderLog() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val titleView = TextView(this).apply {
            text = "Notification Mirror — capture test"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(titleView)

        statusView = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(statusView)

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttonRow.addView(
            Button(this).apply {
                text = "Notification access"
                textSize = 12f
                setOnClickListener { openNotificationAccessSettings() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f),
        )
        buttonRow.addView(
            Button(this).apply {
                text = "Rebind"
                textSize = 12f
                setOnClickListener { requestListenerRebind() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        buttonRow.addView(
            Button(this).apply {
                text = "Clear"
                textSize = 12f
                setOnClickListener { CaptureLog.clear() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f),
        )
        root.addView(buttonRow)

        val hintView = TextView(this).apply {
            text = "In-memory only (no logs, no storage). Entries are lost when the process dies."
            textSize = 11f
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(hintView)

        scrollView = ScrollView(this)
        feedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(feedContainer)
        root.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        CaptureLog.addListener(logListener)
        renderLog()
    }

    override fun onPause() {
        CaptureLog.removeListener(logListener)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Deliberately do not save the view hierarchy: it contains notification text.
        outState.clear()
    }

    private fun openNotificationAccessSettings() {
        val component = ComponentName(this, CaptureListenerService::class.java)
        val attempts = mutableListOf<Intent>()
        attempts += Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(
                Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                component.flattenToString(),
            )
        attempts += Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)

        for (intent in attempts) {
            try {
                startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // Try the next, more general settings action.
            } catch (_: SecurityException) {
                // Try the next, more general settings action.
            }
        }
        Toast.makeText(this, "Notification access settings unavailable", Toast.LENGTH_LONG).show()
    }

    private fun requestListenerRebind() {
        val component = ComponentName(this, CaptureListenerService::class.java)
        try {
            NotificationListenerService.requestRebind(component)
            CaptureLog.add(
                CaptureLog.Kind.NOTE,
                "requestRebind() called from UI",
                emptyList(),
            )
        } catch (t: Throwable) {
            CaptureLog.add(
                CaptureLog.Kind.NOTE,
                "requestRebind() threw ${t.javaClass.simpleName}",
                emptyList(),
            )
        }
    }

    private fun hasNotificationAccess(): Boolean {
        val component = ComponentName(this, CaptureListenerService::class.java)
        return try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.isNotificationListenerAccessGranted(component)
        } catch (t: Throwable) {
            false
        }
    }

    private fun renderLog() {
        feedContainer.removeAllViews()
        val entries = CaptureLog.snapshot()
        if (entries.isEmpty()) {
            feedContainer.addView(
                TextView(this).apply {
                    text = "No events yet. Grant notification access, then post a test notification."
                    textSize = 13f
                },
            )
        }
        for (entry in entries) {
            val tags = buildList {
                if (entry.hiddenCandidate) add("[NO READABLE CONTENT]")
                if (entry.wouldSkip) add("[WOULD SKIP IN APP]")
            }.joinToString(" ")
            val header = "${timeFormat.format(Date(entry.timeMs))}  ${entry.kind}  ${entry.headline}"
            val text = buildString {
                append(header)
                if (tags.isNotEmpty()) {
                    append("  ")
                    append(tags)
                }
                if (entry.details.isNotEmpty()) {
                    append('\n')
                    append(entry.details.joinToString("\n"))
                }
            }
            val entryView = TextView(this).apply {
                this.text = text
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(0, dp(4), 0, dp(8))
            }
            feedContainer.addView(entryView)
        }

        val connected = CaptureLog.connected
        val connectionText = when (connected) {
            true -> "CONNECTED"
            false -> "DISCONNECTED"
            null -> "not connected yet"
        }
        val access = if (hasNotificationAccess()) "granted" else "NOT granted"
        statusView.text = "Access: $access\nListener: $connectionText\nCaptured: ${entries.size} (max 50, in memory)"
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
