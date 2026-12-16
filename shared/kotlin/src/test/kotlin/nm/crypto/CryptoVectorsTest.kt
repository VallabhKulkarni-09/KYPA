package nm.crypto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class CryptoVectorsTest {
    private val vectorsFile: JsonObject = run {
        val path = System.getProperty("vectors.path")
        assertNotNull(path, "vectors.path system property is required")
        Json.parseToJsonElement(File(path!!).readText(Charsets.UTF_8)).jsonObject
    }

    private fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.content
    private fun JsonObject.number(name: String): Int = getValue(name).jsonPrimitive.int

    private fun vectors(): JsonArray = vectorsFile.getValue("vectors").jsonArray

    private fun JsonElement.obj(): JsonObject = jsonObject
    private fun JsonElement.arr(): JsonArray = jsonArray

    @Test
    fun protocolMetadataMatchesImplementation() {
        assertEquals(1, vectorsFile.number("format"))
        assertEquals(1, vectorsFile.number("protocolVersion"))

        val kdf = vectorsFile.getValue("kdf").obj()
        assertEquals(CryptoEngine.KDF_ALG, kdf.text("alg"))
        assertEquals(CryptoEngine.DEFAULT_ITERATIONS, kdf.number("defaultIterations"))
        assertEquals(100_000, kdf.number("minIterations"))
        assertEquals(2_000_000, kdf.number("maxIterations"))
        assertEquals(16, kdf.number("saltBytes"))
        assertEquals(32, kdf.number("masterKeyBytes"))

        val hkdf = vectorsFile.getValue("hkdf").obj()
        assertEquals("HKDF-SHA256", hkdf.text("alg"))
        assertEquals(CryptoEngine.HKDF_CHECK_INFO, hkdf.text("checkInfo"))
        assertEquals(CryptoEngine.HKDF_EVENTS_INFO, hkdf.text("eventsInfo"))
        assertEquals(32, hkdf.number("keyBytes"))
        assertArrayEquals(ByteArray(32), CryptoEngine.base64UrlDecode(hkdf.text("salt")))

        val aes = vectorsFile.getValue("aesGcm").obj()
        assertEquals("AES-256-GCM", aes.text("alg"))
        assertEquals(32, aes.number("keyBytes"))
        assertEquals(12, aes.number("nonceBytes"))
        assertEquals(16, aes.number("tagBytes"))

        val check = vectorsFile.getValue("check").obj()
        assertEquals(CryptoEngine.CHECK_PLAINTEXT, check.text("plaintext"))
        assertEquals(CryptoEngine.CHECK_AAD, check.text("aad"))
        assertEquals(12, check.number("nonceBytes"))
        assertEquals(39, check.number("wireBytes"))

        val event = vectorsFile.getValue("event").obj()
        assertEquals("nm1", event.text("aadPrefix"))
        assertEquals(4, event.number("noncePrefixBytes"))
        assertEquals(8, event.number("counterBytes"))
        assertEquals(
            CryptoEngine.PADDING_BUCKETS.toList(),
            event.getValue("paddingBuckets").arr().map { it.jsonPrimitive.int },
        )
    }

    @Test
    fun secretNormalisationAndKeyDerivation() {
        assertTrue(vectors().isNotEmpty(), "no vectors in file")
        for (element in vectors()) {
            val vector = element.obj()
            val label = "vector ${vector.text("name")}"
            assertEquals(vector.text("normalizedSecret"), CryptoEngine.normalizeSecret(vector.text("secret")), "$label: NFKC")
            assertEquals(CryptoEngine.DEFAULT_ITERATIONS, vector.number("iterations"), "$label: iterations")

            val salt = CryptoEngine.base64UrlDecode(vector.text("salt"))
            assertEquals(16, salt.size, "$label: salt length")
            val masterKey = CryptoEngine.deriveMasterKey(vector.text("secret"), salt, vector.number("iterations"))
            assertEquals(32, masterKey.size, "$label: master key length")
            assertEquals(vector.text("masterKey"), CryptoEngine.base64UrlEncode(masterKey), "$label: masterKey")

            val checkKey = CryptoEngine.deriveCheckKey(masterKey)
            val eventsKey = CryptoEngine.deriveEventsKey(masterKey)
            assertEquals(vector.text("checkKey"), CryptoEngine.base64UrlEncode(checkKey), "$label: checkKey")
            assertEquals(vector.text("eventsKey"), CryptoEngine.base64UrlEncode(eventsKey), "$label: eventsKey")
            assertFalse(checkKey.contentEquals(eventsKey), "$label: keys must be distinct")
        }
    }

    @Test
    fun checkValueEncryptsAndDecrypts() {
        for (element in vectors()) {
            val vector = element.obj()
            val label = "vector ${vector.text("name")}"
            val check = vector.getValue("check").obj()
            val checkKey = CryptoEngine.base64UrlDecode(vector.text("checkKey"))
            val nonce = CryptoEngine.base64UrlDecode(check.text("nonce"))
            val ct = CryptoEngine.base64UrlDecode(check.text("ct"))
            val wire = CryptoEngine.base64UrlDecode(check.text("wire"))

            assertEquals(12, nonce.size, "$label: check nonce length")
            assertEquals(11 + 16, ct.size, "$label: check ct length")
            assertEquals(39, wire.size, "$label: check wire length")
            assertArrayEquals(CryptoEngine.checkWire(nonce, ct), wire, "$label: check wire")
            assertArrayEquals(wire, CryptoEngine.checkWire(check.text("wire")), "$label: check wire decode")

            val plaintext = CryptoEngine.CHECK_PLAINTEXT.toByteArray(Charsets.UTF_8)
            val encrypted = CryptoEngine.aesGcmEncrypt(checkKey, nonce, CryptoEngine.checkAad(), plaintext)
            assertEquals(check.text("ct"), CryptoEngine.base64UrlEncode(encrypted), "$label: check ct")

            val decrypted = CryptoEngine.aesGcmDecrypt(checkKey, nonce, CryptoEngine.checkAad(), ct)
            assertArrayEquals(plaintext, decrypted, "$label: check decrypt")
            assertTrue(CryptoEngine.isValidCheckPlaintext(decrypted), "$label: check plaintext compare")
        }
    }

    @Test
    fun eventEnvelopesMatchVectors() {
        val buckets = CryptoEngine.PADDING_BUCKETS
        for (element in vectors()) {
            val vector = element.obj()
            val label = "vector ${vector.text("name")}"
            val eventsKey = CryptoEngine.base64UrlDecode(vector.text("eventsKey"))
            val events = vector.getValue("events").arr()
            assertTrue(events.isNotEmpty(), "$label: no events")
            val sessionPrefix = events.first().obj().text("prefix")

            for (eventElement in events) {
                val event = eventElement.obj()
                val eventLabel = "$label event ${event.text("name")}"
                val prefix = CryptoEngine.base64UrlDecode(event.text("prefix"))
                assertEquals(4, prefix.size, "$eventLabel: prefix length")
                assertEquals(sessionPrefix, event.text("prefix"), "$eventLabel: one prefix per session")

                val seq = event.getValue("seq").jsonPrimitive.long
                val nonce = CryptoEngine.base64UrlDecode(event.text("nonce"))
                assertArrayEquals(CryptoEngine.buildEventNonce(prefix, seq), nonce, "$eventLabel: nonce")

                val code = event.text("code")
                val aad = CryptoEngine.eventAad(code, seq)
                assertEquals(event.text("aad"), String(aad, Charsets.UTF_8), "$eventLabel: aad")

                val paddedPlaintext = CryptoEngine.base64UrlDecode(event.text("plaintext"))
                val paddedFromJson = CryptoEngine.padPlaintext(
                    event.text("plaintextJson").toByteArray(Charsets.UTF_8),
                )
                assertArrayEquals(paddedFromJson, paddedPlaintext, "$eventLabel: padding")
                assertTrue(paddedPlaintext.size in buckets.toList(), "$eventLabel: bucket size")

                val jsonBytes = CryptoEngine.unpadPlaintext(paddedPlaintext)
                assertArrayEquals(
                    event.text("plaintextJson").toByteArray(Charsets.UTF_8),
                    jsonBytes,
                    "$eventLabel: unpadding",
                )
                val parsed = Json.parseToJsonElement(String(jsonBytes, Charsets.UTF_8)).jsonObject
                val original = Json.parseToJsonElement(event.text("plaintextJson")).jsonObject
                assertEquals(original, parsed, "$eventLabel: plaintext JSON")

                val encrypted = CryptoEngine.aesGcmEncrypt(eventsKey, nonce, aad, paddedPlaintext)
                assertEquals(event.text("ct"), CryptoEngine.base64UrlEncode(encrypted), "$eventLabel: ct")

                val ct = CryptoEngine.base64UrlDecode(event.text("ct"))
                val decrypted = CryptoEngine.aesGcmDecrypt(eventsKey, nonce, aad, ct)
                assertArrayEquals(paddedPlaintext, decrypted, "$eventLabel: decrypt")
            }
        }
    }
}
