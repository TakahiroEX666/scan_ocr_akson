package com.aksonocr.scan.data

import android.content.Context

/**
 * The person's own names, used to tell a transfer between their own accounts
 * ([com.aksonocr.scan.pipeline.RecordKind.SELF_TRANSFER]) from a payment to someone else.
 *
 * Without it, a slip whose receiver is the person's own name is filed as spending — and that
 * silently doubles the month's expenses. Three of the first real lab slips already contained
 * such a transfer, which is why this is stored before any UI exists: the pipeline needs it,
 * the settings screen can come later.
 *
 * Stored in `SharedPreferences` (no dependency, no schema) as `\n`-separated names.
 */
class OwnerStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The configured names, trimmed and without blanks. */
    fun names(): List<String> = prefs.getString(KEY_NAMES, "")
        .orEmpty()
        .split('\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    /** Replaces every configured name. An empty list clears them. */
    fun save(names: List<String>) {
        val cleaned = names.map { it.trim() }.filter { it.isNotEmpty() }
        prefs.edit().putString(KEY_NAMES, cleaned.joinToString("\n")).apply()
    }

    private companion object {
        const val PREFS = "aksonocr_settings"
        const val KEY_NAMES = "owner_names"
    }
}
