package com.notificationmirror.app.core

sealed interface BuildResult {
    data class Built(val event: PlainEvent) : BuildResult

    /** Metadata alone is larger than the maximum plaintext size. Counted once as a drop. */
    data object Oversized : BuildResult
}

/**
 * Builds the protocol §2.5 plaintext within the size limit (Req 8). Never throws for size:
 * an event that cannot fit returns [BuildResult.Oversized].
 */
fun buildPlaintext(
    kind: Kind,
    raw: RawNotification,
    parsed: ParsedNotification,
    hideForApp: Boolean,
    nowMs: Long,
    cfg: SessionConfig,
): BuildResult {
    val hidden = kind != Kind.REMOVED && (parsed.contentHidden || hideForApp)
    val empty = hidden || kind == Kind.REMOVED
    var title = if (empty) "" else parsed.title.takeCodePoints(cfg.maxTitleChars)
    var text = if (empty) "" else parsed.text.takeCodePoints(cfg.maxTextChars)
    val app = (raw.appLabel ?: "").takeCodePoints(cfg.maxAppChars)
    var event = PlainEvent(kind, raw.key, raw.pkg, app, title, text, nowMs, hidden)
    // Halve text first, then title, until the JSON fits (Req 8.4). Each step strictly
    // shortens one of them, so the loop terminates.
    while (Wire.plaintextUtf8Size(event) > cfg.maxPlaintextBytes) {
        when {
            text.isNotEmpty() -> text = text.takeCodePoints(text.codePointCount() / 2)
            title.isNotEmpty() -> title = title.takeCodePoints(title.codePointCount() / 2)
            else -> return BuildResult.Oversized
        }
        event = event.copy(title = title, text = text)
    }
    return BuildResult.Built(event)
}
