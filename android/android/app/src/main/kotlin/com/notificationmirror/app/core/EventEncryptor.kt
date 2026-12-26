package com.notificationmirror.app.core

import nm.crypto.CryptoEngine

/** AES-256-GCM encrypt returning ciphertext || tag. A seam for failure-injection tests. */
fun interface AeadEncrypt {
    fun encrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray
}

val DefaultAead = AeadEncrypt { key, nonce, aad, plaintext -> CryptoEngine.aesGcmEncrypt(key, nonce, aad, plaintext) }

/**
 * Turns a [PlainEvent] into a v1 envelope. The only owner of the events key, the nonce
 * prefix and the sequence counter. Not thread-safe: used only on the session executor.
 */
class EventEncryptor(
    private val code: String,
    eventsKey: ByteArray,
    private val prefix: ByteArray,
    private val aead: AeadEncrypt = DefaultAead,
    startSeq: Long = 0,
    private val maxPlaintextBytes: Int = 8192,
) {
    private var eventsKey: ByteArray? = eventsKey

    init {
        require(eventsKey.size == CryptoEngine.AES_KEY_BYTES) { "events key must be 32 bytes" }
        require(prefix.size == CryptoEngine.EVENT_PREFIX_BYTES) { "prefix must be 4 bytes" }
        require(startSeq in 0..MAX_SAFE_SEQ) { "invalid start seq" }
    }

    var lastSeq: Long = startSeq
        private set

    val isDestroyed: Boolean
        get() = eventsKey == null

    fun encrypt(event: PlainEvent): Envelope {
        val key = eventsKey ?: throw IllegalStateException("encryptor destroyed")
        if (lastSeq >= MAX_SAFE_SEQ) throw IllegalStateException("seq would exceed 2^53 - 1")
        val seq = lastSeq + 1
        val json = Wire.plaintextJson(event).toByteArray(Charsets.UTF_8)
        if (json.size > maxPlaintextBytes) throw IllegalArgumentException("plaintext too large")
        val padded = CryptoEngine.padPlaintext(json)
        val nonce = CryptoEngine.buildEventNonce(prefix, seq)
        val ct = aead.encrypt(key, nonce, CryptoEngine.eventAad(code, seq), padded)
        lastSeq = seq // commit only after success
        return Envelope(1, seq, CryptoEngine.base64UrlEncode(nonce), CryptoEngine.base64UrlEncode(ct))
    }

    /** Zero-fills the events key. Later [encrypt] calls throw. */
    fun destroy() {
        eventsKey?.fill(0)
        eventsKey = null
        prefix.fill(0)
    }

    companion object {
        const val MAX_SAFE_SEQ: Long = (1L shl 53) - 1
    }
}
