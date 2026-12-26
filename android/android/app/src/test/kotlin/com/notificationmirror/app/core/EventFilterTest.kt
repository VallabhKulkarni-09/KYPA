package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.pair
import io.kotest.property.arbitrary.set
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EventFilterTest {
    private val cfg = SessionConfig()
    private val own = "com.notificationmirror.app"
    private val pkgs = listOf(own, "a.one", "b.two", "c.three")
    private val parsed = ParsedNotification("t", "x", false)

    private data class Flags(val pkg: String, val ongoing: Boolean, val fgs: Boolean, val summary: Boolean)

    private val flagsArb =
        Arb.bind(Arb.element(pkgs), Arb.boolean(), Arb.boolean(), Arb.boolean()) { p, o, f, s -> Flags(p, o, f, s) }

    /** Property 6: Filter. */
    @Test
    fun onlyAllowedPlainNotificationsAreSent() =
        runBlocking<Unit> {
            checkAll(PROP, flagsArb, Arb.set(Arb.element(pkgs), 0..4)) { f, allowed ->
                val r = raw(pkg = f.pkg, isOngoing = f.ongoing, isForegroundService = f.fgs, isGroupSummary = f.summary)
                val sent = SentKeys()
                val d = EventFilter.decidePosted(r, parsed, FilterSnapshot(own, allowed), sent, 1L, cfg)
                val expected =
                    when {
                        f.pkg == own -> SkipReason.OWN
                        f.ongoing -> SkipReason.ONGOING
                        f.fgs -> SkipReason.FOREGROUND_SERVICE
                        f.summary -> SkipReason.GROUP_SUMMARY
                        f.pkg !in allowed -> SkipReason.NOT_ALLOWED
                        else -> null
                    }
                if (expected == null) {
                    assertTrue(d is Decision.Send)
                    assertTrue(r.key in sent)
                } else {
                    assertEquals(Decision.Skip(expected), d)
                    assertEquals(0, sent.size, "a skip leaves Sent_Keys unchanged")
                }
                if (allowed.isEmpty()) assertFalse(d is Decision.Send)
            }
        }

    private sealed interface Op {
        data class Post(val key: Int, val allowed: Boolean) : Op

        data class Remove(val key: Int) : Op
    }

    private val opArb: Arb<Op> =
        Arb.bind(Arb.int(0..2), Arb.int(0..7), Arb.boolean()) { kind, key, allowed ->
            if (kind == 0) Op.Remove(key) else Op.Post(key, allowed)
        }

    /** Property 7: Removal, and Property 8 for small key sets. */
    @Test
    fun removedOnlyForKeysSentAndNotRemovedSince() =
        runBlocking<Unit> {
            checkAll(PROP, Arb.list(opArb, 0..80)) { ops ->
                val sent = SentKeys()
                val model = mutableSetOf<Int>()
                for (op in ops) {
                    when (op) {
                        is Op.Post -> {
                            val allowed = if (op.allowed) setOf("com.example") else emptySet()
                            val d = EventFilter.decidePosted(raw(key = "k${op.key}"), parsed, FilterSnapshot(own, allowed), sent, 1L, cfg)
                            if (op.allowed) {
                                val e = (d as Decision.Send).event
                                assertEquals(if (op.key in model) Kind.UPDATED else Kind.POSTED, e.kind)
                                model += op.key
                            } else {
                                assertEquals(Decision.Skip(SkipReason.NOT_ALLOWED), d)
                            }
                        }
                        is Op.Remove -> {
                            val d = EventFilter.decideRemoved(raw(key = "k${op.key}"), sent, 1L, cfg)
                            if (op.key in model) {
                                val e = (d as Decision.Send).event
                                assertEquals(Kind.REMOVED, e.kind)
                                assertEquals("", e.title + e.text)
                                assertFalse(e.hidden)
                                model -= op.key
                            } else {
                                assertEquals(Decision.Skip(SkipReason.NOT_SENT_BEFORE), d)
                            }
                        }
                    }
                }
            }
        }

    /** Property 8: Kind, with more than 1,000 distinct keys and LRU eviction (Req 10.7). */
    @Test
    fun kindFollowsLruModel() =
        runBlocking<Unit> {
            checkAll(PROP_SLOW, Arb.list(Arb.pair(Arb.int(0..1400), Arb.boolean()), 1100..1600)) { posts ->
                val sent = SentKeys(1000)
                val model = LinkedHashSet<Int>()
                for ((key, _) in posts) {
                    val e = (EventFilter.decidePosted(raw(key = "k$key"), parsed, FilterSnapshot(own, setOf("com.example")), sent, 1L, cfg) as Decision.Send).event
                    assertEquals(if (key in model) Kind.UPDATED else Kind.POSTED, e.kind)
                    model.remove(key)
                    if (model.size >= 1000) model.remove(model.first())
                    model.add(key)
                }
                assertEquals(model.map { "k$it" }, sent.snapshot())
            }
        }

    @Test
    fun ownPackageSkippedEvenWhenAllowed() {
        assertEquals(Decision.Skip(SkipReason.OWN), EventFilter.decidePosted(raw(pkg = own), parsed, FilterSnapshot(own, setOf(own)), SentKeys(), 1, cfg))
    }

    @Test
    fun postedUpdatedRemoved() {
        val sent = SentKeys()
        val f = FilterSnapshot(own, setOf("com.example"))
        assertEquals(Kind.POSTED, (EventFilter.decidePosted(raw(), parsed, f, sent, 1, cfg) as Decision.Send).event.kind)
        assertEquals(Kind.UPDATED, (EventFilter.decidePosted(raw(), parsed, f, sent, 2, cfg) as Decision.Send).event.kind)
        val removed = (EventFilter.decideRemoved(raw(), sent, 3, cfg) as Decision.Send).event
        assertEquals(Kind.REMOVED, removed.kind)
        assertEquals(raw().key, removed.id)
        assertEquals(Decision.Skip(SkipReason.NOT_SENT_BEFORE), EventFilter.decideRemoved(raw(), sent, 4, cfg))
    }

    @Test
    fun removalAfterAppTakenOffAllowList() {
        val sent = SentKeys()
        EventFilter.decidePosted(raw(), parsed, FilterSnapshot(own, setOf("com.example")), sent, 1, cfg)
        // The allow list no longer matters for removal (Req 10.4).
        assertTrue(EventFilter.decideRemoved(raw(), sent, 2, cfg) is Decision.Send)
    }

    @Test
    fun unknownKeyRemoval() {
        assertEquals(Decision.Skip(SkipReason.NOT_SENT_BEFORE), EventFilter.decideRemoved(raw(key = "never"), SentKeys(), 1, cfg))
    }

    @Test
    fun oversizedIsPassedUp() {
        val sent = SentKeys()
        val d = EventFilter.decidePosted(raw(key = "k".repeat(9000)), parsed, FilterSnapshot(own, setOf("com.example")), sent, 1, cfg)
        assertEquals(Decision.Oversized, d)
        assertEquals(0, sent.size)
    }

    @Test
    fun lruEvictionOrder() {
        val keys = SentKeys(3)
        keys.touchOrAdd("a")
        keys.touchOrAdd("b")
        keys.touchOrAdd("c")
        keys.touchOrAdd("a") // a becomes most recent
        keys.touchOrAdd("d") // evicts b
        assertEquals(listOf("c", "a", "d"), keys.snapshot())
        assertFalse("b" in keys)
        assertTrue(keys.remove("c"))
        assertFalse(keys.remove("c"))
        keys.clear()
        assertEquals(0, keys.size)
    }
}
