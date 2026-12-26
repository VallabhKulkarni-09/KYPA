package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Property 5: Hidden (kept separate from the totality property, task 5.3). */
class HiddenContentPropertyTest {
    private val cfg = SessionConfig()

    private fun hasCandidate(r: RawNotification): Boolean {
        fun ok(s: String?) = !s.isNullOrBlank()
        return ok(r.title) || ok(r.titleBig) || ok(r.conversationTitle) || ok(r.lastMessage?.sender) ||
            ok(r.lastMessage?.text) || ok(r.bigText) || ok(r.text) || ok(r.subText) ||
            r.textLines.orEmpty().any { ok(it) }
    }

    @Test
    fun hiddenImpliesEmptyAndIsStillSent() =
        runBlocking<Unit> {
            checkAll(PROP, rawArb, Arb.boolean()) { r0, hideApp ->
                val r = r0.copy(pkg = "com.allowed")
                val parsed = NotificationParser.parse(r)
                if (parsed.contentHidden) assertEquals("", parsed.title + parsed.text)
                if (!hasCandidate(r) || r.rankingSuspended == true) assertTrue(parsed.contentHidden)
                val filters = FilterSnapshot("com.own", setOf("com.allowed"), if (hideApp) setOf("com.allowed") else emptySet())
                val d = EventFilter.decidePosted(r, parsed, filters, SentKeys(), 1L, cfg)
                assertTrue(d is Decision.Send, "allowed package is never dropped")
                val e = (d as Decision.Send).event
                if (e.hidden) assertEquals("", e.title + e.text)
                assertEquals(parsed.contentHidden || hideApp, e.hidden)
            }
        }
}
