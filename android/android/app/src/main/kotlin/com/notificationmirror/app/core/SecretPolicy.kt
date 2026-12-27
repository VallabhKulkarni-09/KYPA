package com.notificationmirror.app.core

import nm.crypto.CryptoEngine

enum class SecretCheck(val wire: String?) {
    Ok(null),
    TooShort("too_short"),
    TooCommon("too_common"),
}

/** Secret validation on the NFKC form (Req 2.1 to 2.4, OQ-1 default). */
object SecretPolicy {
    const val MIN_CODE_POINTS = 10
    const val MIN_DISTINCT_CODE_POINTS = 4
    private const val COMMON_RESOURCE = "common_secrets.txt"

    /** Lowercased NFKC entries of the bundled list (see licences.txt). */
    val COMMON_SECRETS: Set<String> by lazy { loadResourceLines(COMMON_RESOURCE).toHashSet() }

    fun validate(secret: CharArray, common: Set<String> = COMMON_SECRETS): SecretCheck {
        // String copies cannot be wiped (best effort, HLD §7); keep them local.
        val normalized = CryptoEngine.normalizeSecret(String(secret))
        if (normalized.codePointCount() < MIN_CODE_POINTS) return SecretCheck.TooShort
        // Lowercase only for the lookup; what is hashed is never changed (Req 2.5).
        if (normalized.lowercase() in common) return SecretCheck.TooCommon
        if (normalized.codePoints().distinct().count() < MIN_DISTINCT_CODE_POINTS) return SecretCheck.TooCommon
        return SecretCheck.Ok
    }
}

/**
 * Bundled resources live at this absolute path. Never resolve them relative to a class:
 * R8 renames and repackages classes in release builds, which would change the lookup path.
 */
private const val RESOURCE_DIR = "/com/notificationmirror/app/core/"

private fun openResource(name: String) =
    SecretPolicy::class.java.getResourceAsStream(RESOURCE_DIR + name)
        ?: error("missing bundled resource $name")

internal fun loadResourceLines(name: String): List<String> =
    openResource(name).bufferedReader(Charsets.UTF_8).use { reader ->
        reader.readLines().filter { it.isNotEmpty() }
    }

internal fun loadResourceText(name: String): String =
    openResource(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

object Licences {
    val text: String by lazy { loadResourceText("licences.txt") }
}
