package com.notificationmirror.capturetest

import android.app.Notification
import android.content.ComponentName
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Minimal diagnostic notification listener for the Android 17 capture test.
 * It shows what the listener actually receives on screen; it never logs or
 * persists notification content.
 */
class CaptureListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        CaptureLog.setConnected(true)
        val activeCount = try {
            activeNotifications?.size?.toString() ?: "(null)"
        } catch (t: Throwable) {
            "error:${t.javaClass.simpleName}"
        }
        CaptureLog.add(
            CaptureLog.Kind.CONNECTED,
            "Listener connected",
            listOf("activeNotifications=$activeCount"),
        )
    }

    override fun onListenerDisconnected() {
        CaptureLog.setConnected(false)
        CaptureLog.add(
            CaptureLog.Kind.DISCONNECTED,
            "Listener disconnected; requesting rebind",
            emptyList(),
        )
        try {
            NotificationListenerService.requestRebind(
                ComponentName(this, CaptureListenerService::class.java),
            )
        } catch (t: Throwable) {
            CaptureLog.add(
                CaptureLog.Kind.NOTE,
                "requestRebind threw ${t.javaClass.simpleName}",
                emptyList(),
            )
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        capturePosted(sbn, null)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        capturePosted(sbn, rankingMap)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        captureRemoved(sbn, null)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        captureRemoved(sbn, rankingMap)
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
        reason: Int,
    ) {
        captureRemoved(sbn, rankingMap, reason)
    }

    private fun capturePosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        try {
            val snapshot = buildPostedSnapshot(sbn, rankingMap)
            CaptureLog.add(
                kind = CaptureLog.Kind.POSTED,
                headline = snapshot.headline,
                details = snapshot.details,
                hiddenCandidate = snapshot.hiddenCandidate,
                wouldSkip = snapshot.wouldSkip,
            )
        } catch (t: Throwable) {
            // Do not include exception messages, extras or content in the UI.
            CaptureLog.add(
                CaptureLog.Kind.NOTE,
                "Capture failed (${t.javaClass.simpleName}) for ${sbn.packageName}",
                emptyList(),
            )
        }
    }

    private fun captureRemoved(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
        reason: Int? = null,
    ) {
        try {
            val ranking = lookupRanking(sbn.key, rankingMap)
            val details = mutableListOf<String>()
            details += "package=${sbn.packageName}"
            details += "key=${sbn.key}"
            details += if (reason != null) {
                "reason=${reasonLabel(reason)} ($reason)"
            } else {
                "reason=(not provided by callback)"
            }
            details += "rankingSuspended=${ranking?.isSuspended}"
            CaptureLog.add(
                CaptureLog.Kind.REMOVED,
                "Removed ${sbn.packageName}",
                details,
            )
        } catch (t: Throwable) {
            CaptureLog.add(
                CaptureLog.Kind.NOTE,
                "Removal capture failed (${t.javaClass.simpleName}) for ${sbn.packageName}",
                emptyList(),
            )
        }
    }

    private data class PostedSnapshot(
        val headline: String,
        val details: List<String>,
        val hiddenCandidate: Boolean,
        val wouldSkip: Boolean,
    )

    private fun buildPostedSnapshot(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
    ): PostedSnapshot {
        val notification = sbn.notification
        val extras = notification.extras
        val packageName = sbn.packageName
        val appLabel = try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        } catch (t: Throwable) {
            "(unknown)"
        }

        val title = extraString(extras, Notification.EXTRA_TITLE)
        val text = extraString(extras, Notification.EXTRA_TEXT)
        val bigText = extraString(extras, Notification.EXTRA_BIG_TEXT)
        val subText = extraString(extras, Notification.EXTRA_SUB_TEXT)
        val summaryText = extraString(extras, Notification.EXTRA_SUMMARY_TEXT)
        val infoText = extraString(extras, Notification.EXTRA_INFO_TEXT)
        val titleBig = extraString(extras, Notification.EXTRA_TITLE_BIG)
        val conversationTitle = extraString(extras, Notification.EXTRA_CONVERSATION_TITLE)
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.map { it?.toString() }
        val messages = parseMessages(extras, Notification.EXTRA_MESSAGES)
        val historicMessages = parseMessages(extras, Notification.EXTRA_HISTORIC_MESSAGES)

        val ranking = lookupRanking(sbn.key, rankingMap)
        val suspended = ranking?.isSuspended

        val skipReasons = buildList {
            if (packageName == this@CaptureListenerService.packageName) add("own")
            if (sbn.isOngoing) add("ongoing")
            if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) {
                add("groupSummary")
            }
        }

        val readableParts = buildList {
            add(title)
            add(text)
            add(bigText)
            add(subText)
            add(summaryText)
            add(infoText)
            add(titleBig)
            add(conversationTitle)
            textLines?.forEach { add(it) }
            messages.forEach { add(it.text?.toString()) }
            historicMessages.forEach { add(it.text?.toString()) }
        }.filterNot { it.isNullOrBlank() }
        val contentEmpty = readableParts.isEmpty()
        val hiddenCandidate = contentEmpty || suspended == true
        val contentNote = when {
            suspended == true -> "hiddenCandidate=true (ranking.isSuspended=true)"
            contentEmpty -> "hiddenCandidate=true (no readable text extras)"
            else -> "hiddenCandidate=false"
        }

        val details = mutableListOf<String>()
        details += "package=$packageName app=$appLabel"
        details += "key=${sbn.key} id=${sbn.id} user=${sbn.user} postTime=${sbn.postTime} when=${notification.`when`}"
        details += "flags=0x${notification.flags.toString(16)} ongoing=${sbn.isOngoing} clearable=${sbn.isClearable} group=${sbn.isGroup} groupKey=${sbn.groupKey}"
        details += "channel=${notification.channelId} visibility=${visibilityLabel(notification.visibility)} publicVersion=${notification.publicVersion != null}"
        details += "ranking: suspended=$suspended lockscreenOverride=${ranking?.let { visibilityLabel(it.lockscreenVisibilityOverride) }}"
        details += "wouldSkip=${if (skipReasons.isEmpty()) "none" else skipReasons.joinToString(",")}"
        details += "content=$contentNote"
        details += "title=${display(title)}"
        details += "text=${display(text)}"
        details += "bigText=${display(bigText)}"
        details += "subText=${display(subText)}"
        details += "summaryText=${display(summaryText)}"
        details += "infoText=${display(infoText)}"
        details += "titleBig=${display(titleBig)}"
        details += "conversationTitle=${display(conversationTitle)}"
        details += "textLines=${textLines?.let { lines -> "[" + lines.joinToString(", ") { display(it) } + "]" } ?: "(null)"}"
        details += "messages(${messages.size})=${formatMessages(messages)}"
        details += "historicMessages(${historicMessages.size})=${formatMessages(historicMessages)}"

        return PostedSnapshot(
            headline = "$packageName ($appLabel)",
            details = details,
            hiddenCandidate = hiddenCandidate,
            wouldSkip = skipReasons.isNotEmpty(),
        )
    }

    private fun lookupRanking(
        key: String,
        rankingMap: RankingMap?,
    ): Ranking? {
        if (rankingMap == null) return null
        return try {
            val ranking = Ranking()
            if (rankingMap.getRanking(key, ranking)) ranking else null
        } catch (t: Throwable) {
            null
        }
    }

    private fun extraString(extras: Bundle, key: String): String? =
        extras.getCharSequence(key)?.toString()

    @Suppress("DEPRECATION")
    private fun parseMessages(
        extras: Bundle,
        key: String,
    ): List<Notification.MessagingStyle.Message> {
        val bundles = extras.getParcelableArray(key) ?: return emptyList()
        return Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles) ?: emptyList()
    }

    @Suppress("DEPRECATION")
    private fun formatMessages(messages: List<Notification.MessagingStyle.Message>): String {
        if (messages.isEmpty()) return "[]"
        return messages.joinToString(prefix = "[", postfix = "]", separator = "; ") { msg ->
            val sender = msg.senderPerson?.name ?: msg.sender
            "sender=${display(sender?.toString())} text=${display(msg.text?.toString())} ts=${msg.timestamp}"
        }
    }

    private fun display(value: String?): String {
        if (value == null) return "(null)"
        val escaped = value.replace("\n", "\\n").replace("\r", "\\r")
        val clipped = if (escaped.length > MAX_FIELD_CHARS) {
            escaped.take(MAX_FIELD_CHARS) + "…[len=${escaped.length}]"
        } else {
            escaped
        }
        return "\"$clipped\""
    }

    private fun visibilityLabel(value: Int): String = when (value) {
        Notification.VISIBILITY_PUBLIC -> "PUBLIC"
        Notification.VISIBILITY_PRIVATE -> "PRIVATE"
        Notification.VISIBILITY_SECRET -> "SECRET"
        Ranking.VISIBILITY_NO_OVERRIDE -> "NO_OVERRIDE"
        else -> value.toString()
    }

    private fun reasonLabel(reason: Int): String = when (reason) {
        REASON_CANCEL -> "CANCEL"
        REASON_CANCEL_ALL -> "CANCEL_ALL"
        REASON_APP_CANCEL -> "APP_CANCEL"
        REASON_APP_CANCEL_ALL -> "APP_CANCEL_ALL"
        REASON_CLICK -> "CLICK"
        REASON_ERROR -> "ERROR"
        REASON_GROUP_SUMMARY_CANCELED -> "GROUP_SUMMARY_CANCELED"
        REASON_GROUP_OPTIMIZATION -> "GROUP_OPTIMIZATION"
        REASON_LISTENER_CANCEL -> "LISTENER_CANCEL"
        REASON_LISTENER_CANCEL_ALL -> "LISTENER_CANCEL_ALL"
        REASON_PACKAGE_BANNED -> "PACKAGE_BANNED"
        REASON_PACKAGE_CHANGED -> "PACKAGE_CHANGED"
        REASON_PACKAGE_SUSPENDED -> "PACKAGE_SUSPENDED"
        REASON_PROFILE_TURNED_OFF -> "PROFILE_TURNED_OFF"
        REASON_SNOOZED -> "SNOOZED"
        REASON_TIMEOUT -> "TIMEOUT"
        REASON_USER_STOPPED -> "USER_STOPPED"
        REASON_CHANNEL_BANNED -> "CHANNEL_BANNED"
        REASON_CHANNEL_REMOVED -> "CHANNEL_REMOVED"
        REASON_CLEAR_DATA -> "CLEAR_DATA"
        REASON_LOCKDOWN -> "LOCKDOWN"
        REASON_ASSISTANT_CANCEL -> "ASSISTANT_CANCEL"
        REASON_BUNDLE_DISMISSED -> "BUNDLE_DISMISSED"
        REASON_UNAUTOBUNDLED -> "UNAUTOBUNDLED"
        else -> "OTHER"
    }

    private companion object {
        const val MAX_FIELD_CHARS = 800
    }
}
