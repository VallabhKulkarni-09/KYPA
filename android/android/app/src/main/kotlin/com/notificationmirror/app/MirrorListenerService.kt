package com.notificationmirror.app

import android.content.ComponentName
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.notificationmirror.app.core.NotificationParser
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives notifications and hands snapshots to the session controller (Req 7, 19).
 *
 * Overrides the same callback overloads as the capture test without calling super, so the
 * framework's overload chain cannot deliver one notification twice (Req 19.6, [S24]).
 */
class MirrorListenerService : NotificationListenerService() {
    private val labels = ConcurrentHashMap<String, String>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        SessionRegistry.listenerConnected = true
        SessionRegistry.existingController()?.setListenerWarning(null) // Req 19.5
        SafeLog.event("listener connected")
    }

    override fun onListenerDisconnected() {
        SessionRegistry.listenerConnected = false
        SafeLog.event("listener disconnected")
        val c = SessionRegistry.activeController() ?: return
        c.setListenerWarning(ACCESS_LOST) // session keeps running (Req 19.4)
        try {
            requestRebind(ComponentName(this, MirrorListenerService::class.java))
        } catch (t: Throwable) {
            SafeLog.error("requestRebind", t)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = posted(sbn, null)

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) = posted(sbn, rankingMap)

    override fun onNotificationRemoved(sbn: StatusBarNotification) = removed(sbn)

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap?) = removed(sbn)

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap?, reason: Int) = removed(sbn)

    private fun posted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        SessionRegistry.deliveryObserver?.invoke(sbn.packageName, sbn.key)
        val c = SessionRegistry.activeController() ?: return // no content read (Req 7.11)
        try {
            val raw = NotificationSnapshot.from(sbn, ranking(sbn.key, rankingMap), label(sbn.packageName))
            val parsed = NotificationParser.parse(raw)
            // Filtering runs on the session executor so Sent_Keys stays single-threaded.
            c.onNotificationPosted(raw, parsed, FilterStore.get(this).snapshot())
        } catch (t: Throwable) {
            c.reportListenerError(t.javaClass.simpleName) // class name only (Req 19.2)
            SafeLog.error("onNotificationPosted", t)
        }
    }

    private fun removed(sbn: StatusBarNotification) {
        val c = SessionRegistry.activeController() ?: return
        try {
            c.onNotificationRemoved(NotificationSnapshot.forRemoval(sbn))
        } catch (t: Throwable) {
            c.reportListenerError(t.javaClass.simpleName)
            SafeLog.error("onNotificationRemoved", t)
        }
    }

    private fun ranking(key: String, map: RankingMap?): Ranking? {
        if (map == null) return null
        return try {
            Ranking().takeIf { map.getRanking(key, it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun label(pkg: String): String? {
        labels[pkg]?.let { return it }
        return try {
            val pm = packageManager
            pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString().also { labels[pkg] = it }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    companion object {
        const val ACCESS_LOST = "Notification access lost"
    }
}
