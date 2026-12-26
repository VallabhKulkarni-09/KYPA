package com.notificationmirror.app

import nm.crypto.CryptoEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Checks the app's compiled CryptoEngine (from shared/kotlin) against every value in
 * shared/crypto-vectors.json, byte for byte (Req 9.9). Any mismatch fails.
 */
class CryptoVectorsTest {
    private val file: JSONObject =
        run {
            val path = System.getProperty("vectors.path")
            assertNotNull(path, "vectors.path system property is required")
            JSONObject(File(path!!).readText(Charsets.UTF_8))
        }

    private fun vectors(): List<JSONObject> = file.getJSONArray("vectors").objects()

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    private fun b64(value: String): ByteArray = CryptoEngine.base64UrlDecode(value)

    private fun fields(o: JSONObject): Map<String, String> =
        o.keys().asSequence().associateWith { o.get(it).toString() }

    @Test
    fun protocolMetadataMatchesImplementation() {
        assertEquals(1, file.getInt("format"))
        assertEquals(1, file.getInt("protocolVersion"))
        val kdf = file.getJSONObject("kdf")
        assertEquals(CryptoEngine.KDF_ALG, kdf.getString("alg"))
        assertEquals(CryptoEngine.DEFAULT_ITERATIONS, kdf.getInt("defaultIterations"))
        assertEquals(16, kdf.getInt("saltBytes"))
        assertEquals(32, kdf.getInt("masterKeyBytes"))
        val hkdf = file.getJSONObject("hkdf")
        assertEquals(CryptoEngine.HKDF_CHECK_INFO, hkdf.getString("checkInfo"))
        assertEquals(CryptoEngine.HKDF_EVENTS_INFO, hkdf.getString("eventsInfo"))
        assertArrayEquals(ByteArray(32), b64(hkdf.getString("salt")))
        val check = file.getJSONObject("check")
        assertEquals(CryptoEngine.CHECK_PLAINTEXT, check.getString("plaintext"))
        assertEquals(CryptoEngine.CHECK_AAD, check.getString("aad"))
        assertEquals(39, check.getInt("wireBytes"))
        val event = file.getJSONObject("event")
        val buckets = event.getJSONArray("paddingBuckets")
        assertEquals(CryptoEngine.PADDING_BUCKETS.toList(), (0 until buckets.length()).map { buckets.getInt(it) })
    }

    @Test
    fun keyDerivationMatchesVectors() {
        assertTrue(vectors().isNotEmpty(), "no vectors in file")
        for (v in vectors()) {
            val label = "vector ${v.getString("name")}"
            assertEquals(v.getString("normalizedSecret"), CryptoEngine.normalizeSecret(v.getString("secret")), "$label: NFKC")
            val salt = b64(v.getString("salt"))
            val master = CryptoEngine.deriveMasterKey(v.getString("secret"), salt, v.getInt("iterations"))
            assertEquals(v.getString("masterKey"), CryptoEngine.base64UrlEncode(master), "$label: masterKey")
            val checkKey = CryptoEngine.deriveCheckKey(master)
            val eventsKey = CryptoEngine.deriveEventsKey(master)
            assertEquals(v.getString("checkKey"), CryptoEngine.base64UrlEncode(checkKey), "$label: checkKey")
            assertEquals(v.getString("eventsKey"), CryptoEngine.base64UrlEncode(eventsKey), "$label: eventsKey")
            assertFalse(checkKey.contentEquals(eventsKey), "$label: keys distinct")
        }
    }

    @Test
    fun checkValueMatchesVectors() {
        for (v in vectors()) {
            val label = "vector ${v.getString("name")}"
            val check = v.getJSONObject("check")
            val checkKey = b64(v.getString("checkKey"))
            val nonce = b64(check.getString("nonce"))
            val ct = b64(check.getString("ct"))
            val wire = b64(check.getString("wire"))
            assertEquals(39, wire.size, "$label: wire length")
            assertArrayEquals(CryptoEngine.checkWire(nonce, ct), wire, "$label: wire")
            val plaintext = CryptoEngine.CHECK_PLAINTEXT.toByteArray(Charsets.UTF_8)
            val encrypted = CryptoEngine.aesGcmEncrypt(checkKey, nonce, CryptoEngine.checkAad(), plaintext)
            assertEquals(check.getString("ct"), CryptoEngine.base64UrlEncode(encrypted), "$label: ct")
            assertArrayEquals(plaintext, CryptoEngine.aesGcmDecrypt(checkKey, nonce, CryptoEngine.checkAad(), ct), "$label: decrypt")
        }
    }

    @Test
    fun eventEnvelopesMatchVectors() {
        for (v in vectors()) {
            val label = "vector ${v.getString("name")}"
            val eventsKey = b64(v.getString("eventsKey"))
            val events = v.getJSONArray("events").objects()
            assertTrue(events.isNotEmpty(), "$label: no events")
            for (e in events) {
                val l = "$label event ${e.getString("name")}"
                val prefix = b64(e.getString("prefix"))
                val seq = e.getLong("seq")
                val nonce = b64(e.getString("nonce"))
                assertArrayEquals(CryptoEngine.buildEventNonce(prefix, seq), nonce, "$l: nonce")
                val aad = CryptoEngine.eventAad(e.getString("code"), seq)
                assertEquals(e.getString("aad"), String(aad, Charsets.UTF_8), "$l: aad")
                val padded = b64(e.getString("plaintext"))
                assertArrayEquals(CryptoEngine.padPlaintextJson(e.getString("plaintextJson")), padded, "$l: padding")
                val unpadded = CryptoEngine.unpadPlaintext(padded)
                assertArrayEquals(e.getString("plaintextJson").toByteArray(Charsets.UTF_8), unpadded, "$l: unpad")
                assertEquals(fields(JSONObject(e.getString("plaintextJson"))), fields(JSONObject(String(unpadded, Charsets.UTF_8))), "$l: json")
                val encrypted = CryptoEngine.aesGcmEncrypt(eventsKey, nonce, aad, padded)
                assertEquals(e.getString("ct"), CryptoEngine.base64UrlEncode(encrypted), "$l: ct")
                assertArrayEquals(padded, CryptoEngine.aesGcmDecrypt(eventsKey, nonce, aad, b64(e.getString("ct"))), "$l: decrypt")
            }
        }
    }
}
