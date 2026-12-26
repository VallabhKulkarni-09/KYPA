package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import nm.crypto.CryptoEngine
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EventEncryptorTest {
    private val code = "K7M2Q9XD"
    private val prefix = byteArrayOf(1, 2, 3, 4)

    private fun event(text: String = "hello") = PlainEvent(Kind.POSTED, "id", "pkg", "App", "Title", text, 1L, false)

    private fun decrypt(key: ByteArray, env: Envelope): String {
        val nonce = CryptoEngine.base64UrlDecode(env.nonce)
        val padded = CryptoEngine.aesGcmDecrypt(key, nonce, CryptoEngine.eventAad(code, env.seq), CryptoEngine.base64UrlDecode(env.ct))
        return String(CryptoEngine.unpadPlaintext(padded), Charsets.UTF_8)
    }

    /** Property 2: Sequence. `true` in the plan means "inject a failure for this call". */
    @Test
    fun sequenceAndNonces() =
        runBlocking<Unit> {
            checkAll(PROP, Arb.list(Arb.boolean(), 1..60)) { failures ->
                var failNext = false
                val aead = AeadEncrypt { k, n, a, p -> if (failNext) error("injected") else CryptoEngine.aesGcmEncrypt(k, n, a, p) }
                val enc = EventEncryptor(code, ByteArray(32) { 7 }, prefix.copyOf(), aead)
                val seqs = mutableListOf<Long>()
                val nonces = mutableSetOf<String>()
                for (fail in failures) {
                    failNext = fail
                    val before = enc.lastSeq
                    if (fail) {
                        assertThrows(IllegalStateException::class.java) { enc.encrypt(event()) }
                        assertEquals(before, enc.lastSeq)
                    } else {
                        val env = enc.encrypt(event())
                        seqs += env.seq
                        assertTrue(nonces.add(env.nonce))
                    }
                }
                assertEquals((1L..seqs.size).toList(), seqs)
            }
        }

    @Test
    fun envelopeLayout() {
        val key = ByteArray(32) { it.toByte() }
        val enc = EventEncryptor(code, key.copyOf(), prefix.copyOf())
        val env = enc.encrypt(event())
        assertEquals(1, env.v)
        assertEquals(1L, env.seq)
        val nonce = CryptoEngine.base64UrlDecode(env.nonce)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 0, 0, 0, 0, 0, 0, 0, 1), nonce)
        assertEquals(256 + 16, CryptoEngine.base64UrlDecode(env.ct).size)
        assertEquals(Wire.plaintextJson(event()), decrypt(key, env))
        assertEquals("nm1|K7M2Q9XD|1", String(CryptoEngine.eventAad(code, 1), Charsets.UTF_8))
        val env2 = enc.encrypt(event())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 0, 0, 0, 0, 0, 0, 0, 2), CryptoEngine.base64UrlDecode(env2.nonce))
    }

    @Test
    fun paddingBucketEdges() {
        val key = ByteArray(32)
        for (target in listOf(255, 256, 257, 512, 513, 8192)) {
            val baseLen = Wire.plaintextUtf8Size(event(""))
            val e = event("a".repeat(target - baseLen))
            assertEquals(target, Wire.plaintextUtf8Size(e))
            val env = EventEncryptor(code, key.copyOf(), prefix.copyOf()).encrypt(e)
            val expected = CryptoEngine.PADDING_BUCKETS.first { target <= it }
            assertEquals(expected + 16, CryptoEngine.base64UrlDecode(env.ct).size, "target $target")
        }
    }

    @Test
    fun rejectsOversizedPlaintext() {
        val enc = EventEncryptor(code, ByteArray(32), prefix.copyOf())
        val baseLen = Wire.plaintextUtf8Size(event(""))
        assertThrows(IllegalArgumentException::class.java) { enc.encrypt(event("a".repeat(8193 - baseLen))) }
        assertEquals(0L, enc.lastSeq)
    }

    @Test
    fun maxSafeSeqGuard() {
        val enc = EventEncryptor(code, ByteArray(32), prefix.copyOf(), startSeq = EventEncryptor.MAX_SAFE_SEQ - 1)
        assertEquals(EventEncryptor.MAX_SAFE_SEQ, enc.encrypt(event()).seq)
        assertThrows(IllegalStateException::class.java) { enc.encrypt(event()) }
        assertEquals(EventEncryptor.MAX_SAFE_SEQ, enc.lastSeq)
    }

    @Test
    fun destroyZeroFillsAndBlocksUse() {
        val key = ByteArray(32) { 9 }
        val enc = EventEncryptor(code, key, prefix.copyOf())
        enc.destroy()
        assertArrayEquals(ByteArray(32), key)
        assertTrue(enc.isDestroyed)
        assertThrows(IllegalStateException::class.java) { enc.encrypt(event()) }
    }

    @Test
    fun rejectsBadKeyAndPrefix() {
        assertThrows(IllegalArgumentException::class.java) { EventEncryptor(code, ByteArray(16), prefix) }
        assertThrows(IllegalArgumentException::class.java) { EventEncryptor(code, ByteArray(32), ByteArray(3)) }
    }

    @Suppress("unused")
    private val unusedArb = Arb.int(0..1)
}
