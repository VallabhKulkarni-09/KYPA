package com.notificationmirror.app

import android.content.Context
import android.content.SharedPreferences
import com.notificationmirror.app.core.FilterSnapshot

/**
 * Persisted allow list and hidden-content list (Req 6.2, 6.3, 6.13, 17.2). Stores package
 * names only. Starts empty, so nothing is mirrored until the user opts in.
 */
class FilterStore(private val prefs: SharedPreferences, private val ownPackage: String) {
    @Volatile private var current: FilterSnapshot =
        FilterSnapshot(
            ownPackage = ownPackage,
            allowed = prefs.getStringSet(KEY_ALLOWED, null)?.toSet() ?: emptySet(),
            hiddenPackages = prefs.getStringSet(KEY_HIDDEN, null)?.toSet() ?: emptySet(),
        )

    /** Read on every listener callback, so changes apply to the next notification (Req 6.10). */
    fun snapshot(): FilterSnapshot = current

    /**
     * Returns false, and keeps the old list, when the change could not be persisted. Uses
     * commit(), not apply(), because the UI must know whether the write succeeded (Req 6.13).
     */
    @android.annotation.SuppressLint("ApplySharedPref", "UseKtx")
    @Synchronized
    fun setAllowed(pkg: String, allowed: Boolean): Boolean {
        require(pkg.isNotEmpty()) { "package name required" }
        val next = if (allowed) current.allowed + pkg else current.allowed - pkg
        val ok =
            try {
                prefs.edit().putStringSet(KEY_ALLOWED, HashSet(next)).commit()
            } catch (_: Exception) {
                false
            }
        if (ok) current = current.copy(allowed = next)
        return ok
    }

    companion object {
        const val PREFS_NAME = "nm_filters"
        private const val KEY_ALLOWED = "allowed_packages"
        private const val KEY_HIDDEN = "hidden_packages"

        @Volatile private var instance: FilterStore? = null

        fun get(context: Context): FilterStore =
            instance ?: synchronized(this) {
                instance ?: FilterStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                    context.packageName,
                ).also { instance = it }
            }
    }
}
