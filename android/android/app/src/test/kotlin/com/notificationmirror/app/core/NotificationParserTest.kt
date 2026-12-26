package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.orNull
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Arbitrary RawNotification values with nulls, blanks and Unicode. Shared by the parser properties. */
val nullableTextArb: Arb<String?> =
    Arb.choice(unicodeArb(20), Arb.element("", " ", "\t\n", "  x  "), Arb.constant("")).orNull(0.3)

val rawArb: Arb<RawNotification> =
    Arb.bind(
        listOf(
            nullableTextArb, nullableTextArb, nullableTextArb, nullableTextArb,
            nullableTextArb, nullableTextArb, nullableTextArb, nullableTextArb, nullableTextArb,
        ),
    ) { v ->
        RawNotification(
            key = "k", pkg = "p", appLabel = v[0], postTime = 0, isOngoing = false,
            isGroupSummary = false, isForegroundService = false,
            title = v[1], titleBig = v[2], conversationTitle = v[3], text = v[4], bigText = v[5],
            subText = v[6], textLines = listOf(v[7], v[8]),
            lastMessage = if (v[7] == null) null else MessageSnippet(v[8], v[7]),
            rankingSuspended = null,
        )
    }.let { base ->
        Arb.bind(base, Arb.boolean().orNull(0.3), Arb.list(nullableTextArb, 0..3).orNull(0.3)) { r, s, lines ->
            r.copy(rankingSuspended = s, textLines = lines)
        }
    }

/** Property 14: Parser totality. */
class NotificationParserTotalityTest {
    @Test
    fun parseIsTotal() =
        runBlocking<Unit> {
            checkAll(PROP, rawArb) { r ->
                val p = NotificationParser.parse(r)
                assertNotNull(p.title)
                assertNotNull(p.text)
            }
        }
}

class NotificationParserTest {
    @Test
    fun plain() {
        assertEquals(ParsedNotification("Hi", "There", false), NotificationParser.parse(raw(title = " Hi ", text = " There ")))
    }

    @Test
    fun titleOrder() {
        assertEquals("C", NotificationParser.parse(raw(conversationTitle = "C", title = "T", titleBig = "B")).title)
        assertEquals("T", NotificationParser.parse(raw(conversationTitle = " ", title = "T", titleBig = "B")).title)
        assertEquals("B", NotificationParser.parse(raw(title = null, titleBig = "B")).title)
        assertEquals("S", NotificationParser.parse(raw(title = null, lastMessage = MessageSnippet("S", "m"))).title)
    }

    @Test
    fun bigTextBeatsText() {
        assertEquals("long version", NotificationParser.parse(raw(text = "short", bigText = "long version")).text)
    }

    @Test
    fun inboxLines() {
        val p = NotificationParser.parse(raw(text = null, textLines = listOf(" a ", null, "  ", "b")))
        assertEquals("a\nb", p.text)
        val q = NotificationParser.parse(raw(text = null, textLines = listOf(" ", null), subText = "sub"))
        assertEquals("sub", q.text)
    }

    @Test
    fun messagingStyleSenderPrefix() {
        val same = NotificationParser.parse(raw(title = "Alice", text = "x", lastMessage = MessageSnippet("Alice", "Lunch?")))
        assertEquals("Lunch?", same.text)
        val diff = NotificationParser.parse(raw(conversationTitle = "Team", text = "x", lastMessage = MessageSnippet(" Bob ", "Lunch?")))
        assertEquals("Team", diff.title)
        assertEquals("Bob: Lunch?", diff.text)
        val caseDiff = NotificationParser.parse(raw(title = "alice", lastMessage = MessageSnippet("Alice", "m")))
        assertEquals("Alice: m", caseDiff.text)
    }

    @Test
    fun allNullAndAllBlankAreHidden() {
        val allNull = raw(appLabel = null, title = null, text = null, rankingSuspended = null)
        assertEquals(ParsedNotification("", "", true), NotificationParser.parse(allNull))
        val blank = raw(title = " ", text = "\n", titleBig = "", conversationTitle = "\t", bigText = " ", subText = " ", textLines = listOf(" "), lastMessage = MessageSnippet(" ", " "))
        assertEquals(ParsedNotification("", "", true), NotificationParser.parse(blank))
    }

    @Test
    fun suspendedIsHidden() {
        assertEquals(ParsedNotification("", "", true), NotificationParser.parse(raw(rankingSuspended = true)))
        assertFalse(NotificationParser.parse(raw(rankingSuspended = null)).contentHidden)
        assertTrue(NotificationParser.parse(raw(title = "x", text = null, rankingSuspended = true)).contentHidden)
    }
}
