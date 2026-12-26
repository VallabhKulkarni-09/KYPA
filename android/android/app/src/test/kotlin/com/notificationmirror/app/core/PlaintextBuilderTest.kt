package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import nm.crypto.CryptoEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PlaintextBuilderTest {
    private val cfg = SessionConfig()

    /** Property 4: Size. */
    @Test
    fun builtEventsFitAndKeepMetadata() =
        runBlocking<Unit> {
            checkAll(PROP, Arb.enum<Kind>(), unicodeArb(3000), unicodeArb(6000), unicodeArb(300), Arb.boolean()) { kind, title, text, app, hide ->
                val r = raw(key = "0|k|1", pkg = "com.example", appLabel = app)
                val parsed = ParsedNotification(title, text, false)
                when (val res = buildPlaintext(kind, r, parsed, hide, 99L, cfg)) {
                    is BuildResult.Built -> {
                        val e = res.event
                        val bytes = Wire.plaintextUtf8Size(e)
                        assertTrue(bytes <= 8192)
                        assertTrue(CryptoEngine.padPlaintextJson(Wire.plaintextJson(e)).size in listOf(256, 512, 1024, 2048, 4096, 8192))
                        assertFalse(hasLoneSurrogate(e.title) || hasLoneSurrogate(e.text) || hasLoneSurrogate(e.app))
                        assertEquals(kind, e.kind)
                        assertEquals(r.key, e.id)
                        assertEquals(r.pkg, e.pkg)
                        assertEquals(app.takeCodePoints(100), e.app)
                        assertEquals(99L, e.ts)
                        assertEquals(kind != Kind.REMOVED && hide, e.hidden)
                        assertTrue(e.title.codePointCount() <= 200 && e.text.codePointCount() <= 2000)
                        assertTrue(parsed.title.startsWith(e.title) || e.title.isEmpty())
                        assertTrue(parsed.text.startsWith(e.text) || e.text.isEmpty())
                    }
                    BuildResult.Oversized -> error("small metadata must always fit")
                }
            }
        }

    @Test
    fun limitsAreExactAtBoundaries() {
        val title = "a".repeat(200)
        val text = "b".repeat(2000)
        val app = "c".repeat(100)
        val e = built(Kind.POSTED, raw(appLabel = app), ParsedNotification(title, text, false))
        assertEquals(title, e.title)
        assertEquals(text, e.text)
        assertEquals(app, e.app)
        val e2 = built(Kind.POSTED, raw(appLabel = app + "c"), ParsedNotification(title + "a", text + "b", false))
        assertEquals(title, e2.title)
        assertEquals(text, e2.text)
        assertEquals(app, e2.app)
    }

    @Test
    fun surrogatePairsAreNotSplitAtLimit() {
        val title = "\uD83D\uDE00".repeat(201)
        val e = built(Kind.POSTED, raw(), ParsedNotification(title, "", false))
        assertEquals(200, e.title.codePointCount())
        assertFalse(hasLoneSurrogate(e.title))
    }

    @Test
    fun textIsHalvedBeforeTitle() {
        // A long key makes the JSON too big even with truncated content.
        val key = "k".repeat(7000)
        val title = "t".repeat(200)
        val text = "x".repeat(2000)
        val e = built(Kind.POSTED, raw(key = key), ParsedNotification(title, text, false))
        assertTrue(Wire.plaintextUtf8Size(e) <= 8192)
        assertEquals(title, e.title)
        assertTrue(e.text.length < 2000)
        val bigKey = "k".repeat(8000)
        val e2 = built(Kind.POSTED, raw(key = bigKey), ParsedNotification(title, text, false))
        assertEquals("", e2.text)
        assertTrue(e2.title.length < 200)
        assertEquals(bigKey, e2.id)
    }

    @Test
    fun hugeKeyIsOversized() {
        val res = buildPlaintext(Kind.POSTED, raw(key = "k".repeat(9000)), ParsedNotification("t", "x", false), false, 0, cfg)
        assertEquals(BuildResult.Oversized, res)
    }

    @Test
    fun removedEventsAreEmptyAndNotHidden() {
        val e = built(Kind.REMOVED, raw(), ParsedNotification("t", "x", true), hide = true)
        assertEquals("", e.title)
        assertEquals("", e.text)
        assertFalse(e.hidden)
    }

    @Test
    fun hiddenEventsAreEmpty() {
        val e = built(Kind.UPDATED, raw(), ParsedNotification("t", "x", false), hide = true)
        assertTrue(e.hidden)
        assertEquals("", e.title + e.text)
        val e2 = built(Kind.POSTED, raw(), ParsedNotification("", "", true))
        assertTrue(e2.hidden)
    }

    @Test
    fun nullLabelGivesEmptyApp() {
        assertEquals("", built(Kind.POSTED, raw(appLabel = null), ParsedNotification("t", "x", false)).app)
    }

    private fun built(kind: Kind, r: RawNotification, p: ParsedNotification, hide: Boolean = false): PlainEvent =
        (buildPlaintext(kind, r, p, hide, 1L, cfg) as BuildResult.Built).event
}
