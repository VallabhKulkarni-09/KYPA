package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import java.util.PriorityQueue
import java.util.Random

/** At least 100 cases per property (Req 20.4). Kotest prints the seed and shrunk input on failure (Req 20.7). */
val PROP = PropTestConfig(iterations = 200)
val PROP_SLOW = PropTestConfig(iterations = 100)

/** Fake clock driven by [FakeExecutor]. */
class FakeClock(var now: Long = 1_765_800_000_000L) : Clock {
    override fun nowMs(): Long = now
}

/**
 * Deterministic serial executor with virtual time. [runPending] runs immediate tasks;
 * [advance] moves the clock and runs scheduled tasks in (time, insertion) order.
 */
class FakeExecutor(val clock: FakeClock) : SerialExecutor {
    private class Item(val at: Long, val order: Long, val task: () -> Unit) {
        var cancelled = false
    }

    private var counter = 0L
    private val items = PriorityQueue<Item>(compareBy<Item>({ it.at }, { it.order }))

    override fun execute(task: () -> Unit) {
        items.add(Item(clock.now, counter++, task))
    }

    override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
        val item = Item(clock.now + delayMs.coerceAtLeast(0), counter++, task)
        items.add(item)
        return Cancellable { item.cancelled = true }
    }

    /** Runs every task due now, including tasks they post. */
    fun runPending() {
        while (true) {
            val head = items.peek() ?: return
            if (head.at > clock.now) return
            items.poll()
            if (!head.cancelled) head.task()
        }
    }

    /** Advances virtual time by [ms], running tasks at their due times. */
    fun advance(ms: Long) {
        val target = clock.now + ms
        runPending()
        while (true) {
            val head = items.peek() ?: break
            if (head.at > target) break
            clock.now = maxOf(clock.now, head.at)
            runPending()
        }
        clock.now = target
        runPending()
    }

    fun pendingScheduled(): Int = items.count { !it.cancelled }
}

/** Seeded, deterministic randomness for tests. */
class SeededRandom(seed: Long = 42) : SecureRandomSource {
    private val r = Random(seed)

    override fun bytes(count: Int): ByteArray = ByteArray(count).also { r.nextBytes(it) }

    override fun nextLong(from: Long, untilExclusive: Long): Long = from + Math.floorMod(r.nextLong(), untilExclusive - from)

    override fun nextInt(bound: Int): Int = r.nextInt(bound)
}

fun raw(
    key: String = "0|com.example|1|null|10001",
    pkg: String = "com.example",
    appLabel: String? = "Example",
    title: String? = "Title",
    text: String? = "Text",
    isOngoing: Boolean = false,
    isGroupSummary: Boolean = false,
    isForegroundService: Boolean = false,
    titleBig: String? = null,
    conversationTitle: String? = null,
    bigText: String? = null,
    subText: String? = null,
    textLines: List<String?>? = null,
    lastMessage: MessageSnippet? = null,
    rankingSuspended: Boolean? = false,
) = RawNotification(
    key, pkg, appLabel, 0L, isOngoing, isGroupSummary, isForegroundService,
    title, titleBig, conversationTitle, text, bigText, subText, textLines, lastMessage, rankingSuspended,
)

private val codePointArb: Arb<Int> =
    Arb.choice(
        Arb.int(0x20..0x7E),
        Arb.int(0x00..0x1F),
        Arb.element('"'.code, '\\'.code, '/'.code, 0x7F, 0x2028, 0x2029, 0xFEFF),
        Arb.int(0xA0..0x24F),
        Arb.int(0x4E00..0x4FFF),
        Arb.int(0x1F600..0x1F64F),
        Arb.int(0x10000..0x10FFFF),
    )

/** Arbitrary Unicode strings (control characters, quotes, surrogate pairs), no lone surrogates. */
fun unicodeArb(maxCodePoints: Int = 64): Arb<String> =
    Arb.list(codePointArb, 0..maxCodePoints).map { cps ->
        buildString { cps.forEach { appendCodePoint(it) } }
    }

fun hasLoneSurrogate(s: String): Boolean {
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (Character.isHighSurrogate(c)) {
            if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return true
            i += 2
            continue
        }
        if (Character.isLowSurrogate(c)) return true
        i++
    }
    return false
}

/** Key names of a JSON object (the Android org.json API used at compile time has no keySet). */
fun org.json.JSONObject.keyNames(): Set<String> = keys().asSequence().toSet()
