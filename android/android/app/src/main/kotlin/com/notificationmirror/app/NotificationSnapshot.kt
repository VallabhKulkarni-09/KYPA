package com.notificationmirror.app

import android.app.Notification
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.StatusBarNotification
import com.notificationmirror.app.core.MessageSnippet
import com.notificationmirror.app.core.RawNotification

/** Builds the pure-Kotlin snapshot from Android types (task 13.5). Never logs or keeps content. */
object NotificationSnapshot {
    fun from(sbn: StatusBarNotification, ranking: Ranking?, appLabel: String?): RawNotification {
        val n = sbn.notification
        val extras: Bundle = n.extras ?: Bundle.EMPTY
        return RawNotification(
            key = sbn.key,
            pkg = sbn.packageName,
            appLabel = appLabel,
            postTime = sbn.postTime,
            isOngoing = sbn.isOngoing,
            isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            isForegroundService = (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            title = extras.text(Notification.EXTRA_TITLE),
            titleBig = extras.text(Notification.EXTRA_TITLE_BIG),
            conversationTitle = extras.text(Notification.EXTRA_CONVERSATION_TITLE),
            text = extras.text(Notification.EXTRA_TEXT),
            bigText = extras.text(Notification.EXTRA_BIG_TEXT),
            subText = extras.text(Notification.EXTRA_SUB_TEXT),
            textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.map { it?.toString() },
            lastMessage = lastMessage(extras),
            rankingSuspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ranking?.isSuspended else null,
        )
    }

    /** Removal needs only the key and package; no content is read. */
    fun forRemoval(sbn: StatusBarNotification): RawNotification =
        RawNotification(
            key = sbn.key, pkg = sbn.packageName, appLabel = null, postTime = sbn.postTime,
            isOngoing = false, isGroupSummary = false, isForegroundService = false,
            title = null, titleBig = null, conversationTitle = null, text = null, bigText = null,
            subText = null, textLines = null, lastMessage = null, rankingSuspended = null,
        )

    private fun Bundle.text(key: String): String? = getCharSequence(key)?.toString()

    @Suppress("DEPRECATION")
    private fun lastMessage(extras: Bundle): MessageSnippet? {
        val bundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val last = Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles).lastOrNull() ?: return null
            return MessageSnippet(last.senderPerson?.name?.toString() ?: last.sender?.toString(), last.text?.toString())
        }
        // API 26 to 29: read the message bundle keys used by Notification.MessagingStyle.
        val last = bundles.lastOrNull { it is Bundle } as Bundle? ?: return null
        var sender = last.getCharSequence("sender")?.toString()
        if (sender == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            sender = (last.getParcelable("sender_person") as? android.app.Person)?.name?.toString()
        }
        return MessageSnippet(sender, last.getCharSequence("text")?.toString())
    }
}
