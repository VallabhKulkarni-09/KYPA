package com.notificationmirror.app.core

import io.kotest.property.Arb
import io.kotest.property.RandomSource
import io.kotest.property.arbitrary.bind
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.next
import io.kotest.property.arbitrary.string
import nm.crypto.CryptoEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Property 1: envelopes from EventEncryptor decrypt with the Node reference
 * (server/tools/demo-crypto.mjs) to the exact plaintext JSON. Needs `node` on PATH.
 */
class CryptoInteropTest {
    private val repoRoot = File(System.getProperty("nm.repoRoot"))
    private val iterations = 100_000 // server minimum, keeps the run short

    @Test
    fun envelopesDecryptWithNodeReference() {
        val seed = System.getProperty("nm.seed")?.toLong() ?: System.nanoTime()
        val rs = RandomSource.seeded(seed)
        val secretArb =
            Arb.element(
                "correct-horse-battery-staple",
                "pässwörd-ünïcödé-ß",
                "ｆｕｌｌｗｉｄｔｈ-ｓｅｃｒｅｔ",
                "日本語のパスフレーズです",
                "emoji-\uD83D\uDE00\uD83D\uDE01-secret",
                "  spaces kept  ",
            )
        val eventArb =
            Arb.bind(Arb.enum<Kind>(), unicodeArb(40), unicodeArb(), unicodeArb(400), Arb.long(0L..(1L shl 50)), Arb.boolean()) { k, t, a, x, ts, h ->
                PlainEvent(k, "0|com.x|1|null|10001", "com.x", a, t, x, ts, h)
            }
        val cases = JSONArray()
        val expected = mutableListOf<List<String>>()
        repeat(10) {
            val secret = secretArb.next(rs) + Arb.string(0..6).next(rs)
            val code = (1..8).map { Wire.CODE_ALPHABET[rs.random.nextInt(32)] }.joinToString("")
            val salt = ByteArray(16).also { rs.random.nextBytes(it) }
            val master = CryptoEngine.deriveMasterKey(secret, salt, iterations)
            val eventsKey = CryptoEngine.deriveEventsKey(master)
            val prefix = ByteArray(4).also { rs.random.nextBytes(it) }
            val enc = EventEncryptor(code, eventsKey, prefix)
            val events = Arb.list(eventArb, 10..12).next(rs)
            val envs = JSONArray()
            events.forEach { e ->
                val env = enc.encrypt(e)
                envs.put(JSONObject().put("v", env.v).put("seq", env.seq).put("nonce", env.nonce).put("ct", env.ct))
            }
            expected += events.map(Wire::plaintextJson)
            cases.put(
                JSONObject()
                    .put("secret", secret)
                    .put("salt", CryptoEngine.base64UrlEncode(salt))
                    .put("iter", iterations)
                    .put("code", code)
                    .put("envelopes", envs),
            )
        }
        val result = runNode(cases.toString())
        var total = 0
        for (i in expected.indices) {
            val got = result.getJSONObject(i).getJSONArray("plaintexts")
            assertEquals(expected[i].size, got.length())
            for (j in expected[i].indices) {
                assertEquals(expected[i][j], got.getString(j), "seed=$seed case=$i event=$j")
                assertEquals(Wire.parsePlaintext(expected[i][j]), Wire.parsePlaintext(got.getString(j)))
                total++
            }
        }
        assertTrue(total >= 100, "at least 100 generated events")
    }

    private fun runNode(input: String): JSONArray {
        val script = File(repoRoot, "android/android/app/src/test/node/decrypt-envelopes.mjs")
        val pb = ProcessBuilder("node", script.absolutePath)
        pb.environment()["NM_REPO_ROOT"] = repoRoot.absolutePath
        pb.redirectError(ProcessBuilder.Redirect.INHERIT)
        val p = pb.start()
        p.outputStream.use { it.write(input.toByteArray(Charsets.UTF_8)) }
        val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText()
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "node timed out")
        assertEquals(0, p.exitValue(), "node failed")
        return JSONArray(out)
    }
}
