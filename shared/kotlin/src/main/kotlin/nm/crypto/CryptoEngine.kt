package nm.crypto

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Notification Mirror v1 cryptographic primitives (JVM/Android native layer).
 * Implements shared/protocol.md. Keep in sync with shared/crypto-vectors.json.
 */
object CryptoEngine {
    const val KDF_ALG = "PBKDF2-HMAC-SHA256"
    const val DEFAULT_ITERATIONS = 600_000
    const val HKDF_CHECK_INFO = "nm-check-v1"
    const val HKDF_EVENTS_INFO = "nm-events-v1"
    const val CHECK_PLAINTEXT = "nm-check-v1"
    const val CHECK_AAD = "nm1|check"
    const val CHECK_NONCE_BYTES = 12
    const val CHECK_WIRE_BYTES = 39
    const val HKDF_SALT_BYTES = 32
    const val MASTER_KEY_BYTES = 32
    const val AES_KEY_BYTES = 32
    const val GCM_NONCE_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val EVENT_PREFIX_BYTES = 4
    val PADDING_BUCKETS = intArrayOf(256, 512, 1024, 2048, 4096, 8192)

    /** Unicode NFKC normalisation; secret bytes are UTF-8 of this string. */
    fun normalizeSecret(secret: String): String = Normalizer.normalize(secret, Normalizer.Form.NFKC)

    /**
     * PBKDF2-HMAC-SHA256 over UTF-8(NFKC(secret)) -> 32-byte master key.
     * JCE's PBEKeySpec converts the password chars using UTF-8 for this algorithm.
     */
    fun deriveMasterKey(secret: String, salt: ByteArray, iterations: Int): ByteArray {
        require(salt.size == 16) { "salt must be 16 bytes" }
        require(iterations >= 1) { "iterations must be positive" }
        val normalized = normalizeSecret(secret)
        val spec = PBEKeySpec(normalized.toCharArray(), salt, iterations, MASTER_KEY_BYTES * 8)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** HKDF-SHA256 with RFC 5869 default salt (32 zero bytes). */
    fun hkdfSha256(ikm: ByteArray, info: String, length: Int = 32): ByteArray {
        require(ikm.isNotEmpty()) { "ikm must not be empty" }
        require(length in 1..(255 * 32)) { "invalid HKDF output length" }
        val salt = ByteArray(HKDF_SALT_BYTES)
        val prk = hmacSha256(salt, ikm)
        val infoBytes = info.toByteArray(Charsets.UTF_8)
        val output = ByteArrayOutputStream(length)
        var previous = ByteArray(0)
        var counter = 1
        while (output.size() < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(infoBytes)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            output.write(previous)
            counter += 1
        }
        return output.toByteArray().copyOf(length)
    }

    fun deriveCheckKey(masterKey: ByteArray): ByteArray = hkdfSha256(masterKey, HKDF_CHECK_INFO)

    fun deriveEventsKey(masterKey: ByteArray): ByteArray = hkdfSha256(masterKey, HKDF_EVENTS_INFO)

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** AES-256-GCM; returns ciphertext || 16-byte tag. */
    fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == AES_KEY_BYTES) { "AES-256 key must be 32 bytes" }
        require(nonce.size == GCM_NONCE_BYTES) { "AES-GCM nonce must be 12 bytes" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    /** AES-256-GCM decrypt of ciphertext || 16-byte tag. */
    fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertextWithTag: ByteArray): ByteArray {
        require(key.size == AES_KEY_BYTES) { "AES-256 key must be 32 bytes" }
        require(nonce.size == GCM_NONCE_BYTES) { "AES-GCM nonce must be 12 bytes" }
        require(ciphertextWithTag.size >= 16) { "ciphertext must include a 16-byte tag" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithTag)
    }

    /** 4-byte random session prefix || 8-byte big-endian seq. */
    fun buildEventNonce(prefix: ByteArray, seq: Long): ByteArray {
        require(prefix.size == EVENT_PREFIX_BYTES) { "event prefix must be 4 bytes" }
        require(seq >= 1) { "seq must be positive" }
        val nonce = ByteArray(GCM_NONCE_BYTES)
        prefix.copyInto(nonce, 0)
        var value = seq
        for (index in 11 downTo 4) {
            nonce[index] = (value and 0xFF).toByte()
            value = value ushr 8
        }
        require(value == 0L) { "seq must fit in an unsigned 64-bit integer" }
        return nonce
    }

    fun eventAad(code: String, seq: Long): ByteArray = "nm1|$code|$seq".toByteArray(Charsets.UTF_8)

    fun checkAad(): ByteArray = CHECK_AAD.toByteArray(Charsets.UTF_8)

    fun padPlaintext(plaintext: ByteArray): ByteArray {
        val bucket = PADDING_BUCKETS.firstOrNull { plaintext.size <= it }
            ?: error("plaintext is ${plaintext.size} bytes, exceeds max bucket ${PADDING_BUCKETS.last()}")
        return ByteArray(bucket) { index -> if (index < plaintext.size) plaintext[index] else 0x20 }
    }

    fun padPlaintextJson(json: String): ByteArray = padPlaintext(json.toByteArray(Charsets.UTF_8))

    fun unpadPlaintext(padded: ByteArray): ByteArray {
        var end = padded.size
        while (end > 0 && padded[end - 1] == 0x20.toByte()) end -= 1
        return padded.copyOf(end)
    }

    fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun base64UrlDecode(value: String): ByteArray {
        require(value.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { "invalid base64url value" }
        require(value.length % 4 != 1) { "invalid base64url length" }
        return Base64.getUrlDecoder().decode(value)
    }

    fun checkWire(nonce: ByteArray, ciphertextWithTag: ByteArray): ByteArray {
        require(nonce.size == CHECK_NONCE_BYTES) { "check nonce must be 12 bytes" }
        val wire = ByteArray(CHECK_NONCE_BYTES + ciphertextWithTag.size)
        nonce.copyInto(wire, 0)
        ciphertextWithTag.copyInto(wire, CHECK_NONCE_BYTES)
        return wire
    }

    fun checkWire(encoded: String): ByteArray = base64UrlDecode(encoded)

    /** Constant-time-ish helper for checking a decrypted check plaintext. */
    fun isValidCheckPlaintext(plaintext: ByteArray): Boolean {
        val expected = CHECK_PLAINTEXT.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(plaintext, expected)
    }
}
