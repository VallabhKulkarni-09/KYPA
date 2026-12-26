package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import nm.crypto.CryptoEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SecretPolicyTest {
    private fun v(s: String) = SecretPolicy.validate(s.toCharArray())

    /** Property 12: Secret policy. */
    @Test
    fun okImpliesRules() =
        runBlocking<Unit> {
            checkAll(PROP, unicodeArb(24)) { s ->
                val n = CryptoEngine.normalizeSecret(s)
                val r = v(s)
                if (r == SecretCheck.Ok) {
                    assertTrue(n.codePointCount() >= 10)
                    assertTrue(n.codePoints().distinct().count() >= 4)
                    assertTrue(n.lowercase() !in SecretPolicy.COMMON_SECRETS)
                }
                if (n.codePointCount() < 10) assertEquals(SecretCheck.TooShort, r)
            }
        }

    @Test
    fun generatorOutputAlwaysValid() =
        runBlocking<Unit> {
            val words = PassphraseGenerator.BUNDLED_WORDS
            val wordSet = words.toHashSet()
            checkAll(PROP, Arb.long()) { seed ->
                val p = PassphraseGenerator(words, SeededRandom(seed)).generate()
                assertEquals(SecretCheck.Ok, v(p))
                val parts = p.split("-")
                assertEquals(5, parts.size)
                assertTrue(parts.all { it in wordSet })
            }
        }

    @Test
    fun examples() {
        assertEquals(SecretCheck.TooShort, v(""))
        assertEquals(SecretCheck.TooShort, v("12345"))
        assertEquals(SecretCheck.TooShort, v("abcdefghi"))
        assertEquals(SecretCheck.TooCommon, v("aaaaaaaaaaaa"))
        assertEquals(SecretCheck.TooCommon, v("ababababab"))
        assertEquals(SecretCheck.TooCommon, v("1234567890"))
        assertEquals(SecretCheck.TooCommon, v("QWERTYUIOP"))
        assertEquals(SecretCheck.Ok, v("river-plum-quiet-north"))
        // NFKC: fullwidth digits normalise to ASCII and count as the common entry.
        assertEquals(SecretCheck.TooCommon, v("１２３４５６７８９０"))
    }

    @Test
    fun validateDoesNotTrimForLength() {
        assertEquals(SecretCheck.TooShort, v("   abc   "))
        assertEquals(SecretCheck.Ok, v("  abcd e  "))
    }

    @Test
    fun wordListChecks() {
        assertEquals(7776, PassphraseGenerator.BUNDLED_WORDS.size)
        val good = (1..7776).map { "w$it" }
        PassphraseGenerator.checkWordList(good)
        assertThrows(IllegalArgumentException::class.java) { PassphraseGenerator.checkWordList(good.dropLast(1)) }
        assertThrows(IllegalArgumentException::class.java) { PassphraseGenerator.checkWordList(good.dropLast(1) + "w1") }
        assertThrows(IllegalArgumentException::class.java) { PassphraseGenerator.checkWordList(good.dropLast(1) + "a-b") }
    }

    @Test
    fun licenceTextIsBundled() {
        assertTrue(Licences.text.contains("EFF Large Wordlist"))
        assertTrue(Licences.text.contains("Creative Commons Attribution 4.0"))
    }
}

class BackoffTest {
    /** Property 11: Backoff. */
    @Test
    fun delayWithinBounds() =
        runBlocking<Unit> {
            checkAll(PROP, Arb.int(1..10_000), Arb.long()) { n, seed ->
                val d = Backoff.delay(n, 1_000, 30_000, SeededRandom(seed))
                val bound = if (n - 1 >= 15) 30_000L else minOf(30_000L, 1_000L * (1L shl (n - 1)))
                assertTrue(d in 0..bound, "n=$n d=$d bound=$bound")
            }
        }

    @Test
    fun upperBounds() {
        assertEquals(1_000, Backoff.upperBound(1, 1_000, 30_000))
        assertEquals(2_000, Backoff.upperBound(2, 1_000, 30_000))
        assertEquals(16_000, Backoff.upperBound(5, 1_000, 30_000))
        assertEquals(30_000, Backoff.upperBound(6, 1_000, 30_000))
        assertEquals(30_000, Backoff.upperBound(Int.MAX_VALUE, 1_000, 30_000))
    }

    @Test
    fun jcaRandomRange() {
        val r = JcaRandom()
        repeat(1000) { assertTrue(r.nextLong(0, 3) in 0..2) }
    }
}
