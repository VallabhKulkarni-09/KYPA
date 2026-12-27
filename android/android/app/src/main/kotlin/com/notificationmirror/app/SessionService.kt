package com.notificationmirror.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.notificationmirror.app.core.EndReason
import com.notificationmirror.app.core.SessionState
import com.notificationmirror.app.core.StatusSnapshot

/**
 * Foreground service that keeps the process alive during a session (Req 16). The controller
 * lives in [SessionRegistry]; this service starts it, shows the ongoing notification with the
 * code, viewer count and Disconnect, and stops itself when the session ends.
 */
class SessionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastShown: String? = null
    private var stopping = false

    private val statusListener: (StatusSnapshot) -> Unit = { s -> main.post { onStatus(s) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
        SessionRegistry.addStatusListener(statusListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart()
            ACTION_STOP -> {

                val c = SessionRegistry.existingController()
                if (c == null || c.status.state == SessionState.Idle || c.status.state == SessionState.Ended) {
                    finish()
                } else {
                    c.stop(EndReason.UserStopped)
                }
            }
            else -> finish()
        }
        return START_NOT_STICKY // never recreated after a kill (Req 16.5)
    }

    private fun handleStart() {
        // startForeground before derivation begins (Req 16.1).
        goForeground(connectingNotification())
        val pending = SessionRegistry.takePendingStart()
        if (pending == null) {
            finish()
            return
        }
        registerNetworkCallback()
        stopping = false
        SessionRegistry.controller(this).start(pending.secret, pending.ttlSeconds)
        SafeLog.event("session start requested")
    }

    private var lastLoggedState: SessionState? = null

    private fun onStatus(s: StatusSnapshot) {
        // State names only (fixed strings); used to time PBKDF2 on devices (Req 21.4).
        if (s.state != lastLoggedState) {
            lastLoggedState = s.state
            SafeLog.event("state ${s.state.wire}")
        }
        when (s.state) {
            SessionState.Ended -> {
                SafeLog.event("session ended")
                finish()
            }
            SessionState.Idle -> Unit
            else -> show(notificationFor(s))
        }
    }

    /** Remove the notification and stop within 2 s of Ended (Req 15.5, 16.11). */
    private fun finish() {
        if (stopping) return
        stopping = true
        unregisterNetworkCallback()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // API 35+: a foreground service time limit was reached (Req 16.8).
        SessionRegistry.existingController()?.stop(EndReason.FgsTimeout)
        finish()
    }

    override fun onDestroy() {
        SessionRegistry.removeStatusListener(statusListener)
        unregisterNetworkCallback()
        val c = SessionRegistry.existingController()
        val state = c?.status?.state
        if (c != null && state != SessionState.Idle && state != SessionState.Ended) {
            c.stop(EndReason.ServiceDestroyed) // no DELETE (Req 16.10)
        }
        super.onDestroy()
    }

    private fun goForeground(n: Notification) {
        lastShown = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) runningForegroundType = foregroundServiceType
    }

    /** Updates the one notification in place (Req 16.4). */
    private fun show(n: Notification) {
        val key = n.extras.getCharSequence(Notification.EXTRA_TITLE).toString() + "|" + n.extras.getCharSequence(Notification.EXTRA_TEXT)
        if (key == lastShown || stopping) return
        lastShown = key
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
    }

    private fun connectingNotification(): Notification = build(getString(R.string.fgs_connecting), null)

    private fun notificationFor(s: StatusSnapshot): Notification =
        when (s.state) {
            SessionState.Deriving, SessionState.CreatingRoom -> connectingNotification()
            else -> {
                val viewers = resources.getQuantityString(R.plurals.fgs_viewers, s.viewers, s.viewers)
                val text = if (s.state == SessionState.Reconnecting) "$viewers · ${getString(R.string.fgs_reconnecting)}" else viewers
                build(getString(R.string.fgs_code, s.displayCode ?: ""), text)
            }
        }

    private fun build(title: String, text: String?): Notification {
        val open =
            PendingIntent.getActivity(
                this, 0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val stop =
            PendingIntent.getService(
                this, 1,
                Intent(this, SessionService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val builder =
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mirror)
                .setContentTitle(title)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, getString(R.string.fgs_disconnect), stop).build())
        if (text != null) builder.setContentText(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cb =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    SessionRegistry.existingController()?.onNetworkAvailable() // Req 12.3
                }
            }
        try {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (t: RuntimeException) {
            SafeLog.error("registerDefaultNetworkCallback", t)
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
        } catch (_: RuntimeException) {
            // already unregistered
        }
    }

    companion object {
        const val ACTION_START = "com.notificationmirror.app.action.START"
        const val ACTION_STOP = "com.notificationmirror.app.action.STOP"
        const val CHANNEL_ID = "mirroring"
        const val NOTIFICATION_ID = 1

        /** Foreground type actually in effect, for the instrumented test (Req 20.5 c). */
        @Volatile var runningForegroundType: Int = -1
            private set

        fun createChannel(context: Context) {
            val channel =
                NotificationChannel(CHANNEL_ID, context.getString(R.string.fgs_channel), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        /** The start Intent carries only the action: no secret and nothing derived from it (Req 16.7). */
        fun startIntent(context: Context): Intent = Intent(context, SessionService::class.java).setAction(ACTION_START)
    }
}
