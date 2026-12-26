package com.notificationmirror.app.core

/** Decides whether a notification is mirrored and builds its plaintext (Req 6, 10). */
object EventFilter {
    fun decidePosted(
        raw: RawNotification,
        parsed: ParsedNotification,
        f: FilterSnapshot,
        sent: SentKeys,
        nowMs: Long,
        cfg: SessionConfig,
    ): Decision {
        // Fixed order (Req 6.11).
        if (raw.pkg == f.ownPackage) return Decision.Skip(SkipReason.OWN)
        if (raw.isOngoing) return Decision.Skip(SkipReason.ONGOING)
        if (raw.isForegroundService) return Decision.Skip(SkipReason.FOREGROUND_SERVICE)
        if (raw.isGroupSummary) return Decision.Skip(SkipReason.GROUP_SUMMARY)
        if (raw.pkg !in f.allowed) return Decision.Skip(SkipReason.NOT_ALLOWED)
        val kind = if (raw.key in sent) Kind.UPDATED else Kind.POSTED
        return when (val built = buildPlaintext(kind, raw, parsed, raw.pkg in f.hiddenPackages, nowMs, cfg)) {
            is BuildResult.Built -> {
                sent.touchOrAdd(raw.key)
                Decision.Send(built.event)
            }
            BuildResult.Oversized -> Decision.Oversized
        }
    }

    /** Removal is sent only for keys sent before, whatever the allow list says now (Req 10.4). */
    fun decideRemoved(
        raw: RawNotification,
        sent: SentKeys,
        nowMs: Long,
        cfg: SessionConfig,
    ): Decision {
        if (raw.key !in sent) return Decision.Skip(SkipReason.NOT_SENT_BEFORE)
        return when (val built = buildPlaintext(Kind.REMOVED, raw, ParsedNotification.EMPTY, false, nowMs, cfg)) {
            is BuildResult.Built -> {
                sent.remove(raw.key)
                Decision.Send(built.event)
            }
            BuildResult.Oversized -> Decision.Oversized
        }
    }
}
