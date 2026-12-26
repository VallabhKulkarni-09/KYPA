package com.notificationmirror.app.core

/** Chooses the title and text to mirror and decides whether content is hidden (Req 7). */
object NotificationParser {
    fun parse(raw: RawNotification): ParsedNotification =
        try {
            parseUnchecked(raw)
        } catch (_: RuntimeException) {
            // Total function (Req 7.10): unexpected data counts as unreadable content.
            ParsedNotification("", "", true)
        }

    private fun clean(s: String?): String? = s?.trim()?.takeIf { it.isNotEmpty() }

    private fun parseUnchecked(raw: RawNotification): ParsedNotification {
        val msg = raw.lastMessage
        val sender = clean(msg?.sender)
        val title =
            clean(raw.conversationTitle)
                ?: clean(raw.title)
                ?: clean(raw.titleBig)
                ?: sender
                ?: ""
        val messageText =
            clean(msg?.text)?.let { t -> if (sender != null && sender != title) "$sender: $t" else t }
        val inbox =
            raw.textLines
                ?.mapNotNull(::clean)
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString("\n")
        val text =
            messageText
                ?: clean(raw.bigText)
                ?: clean(raw.text)
                ?: inbox
                ?: clean(raw.subText)
                ?: ""
        val hidden = (title.isEmpty() && text.isEmpty()) || raw.rankingSuspended == true
        return if (hidden) ParsedNotification("", "", true) else ParsedNotification(title, text, false)
    }
}
