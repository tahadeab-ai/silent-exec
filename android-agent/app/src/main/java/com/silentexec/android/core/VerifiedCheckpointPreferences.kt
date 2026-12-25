package com.silentexec.android.core

import android.content.Context
import android.content.SharedPreferences

/** Single key in a separate app-private preferences file. No legacy slot access. */
internal class SharedPreferencesCheckpointBackend(private val prefs: SharedPreferences) :
    VerifiedCheckpointStore.Backend {
    override fun read(): String? = prefs.getString(KEY, null)

    override fun commit(value: String): Boolean = prefs.edit().putString(KEY, value).commit()

    companion object {
        private const val KEY = "typed_checkpoint_v1"
    }
}

/**
 * Single writer per application process. Other processes or direct preference
 * mutation are unsupported. No migration/reset/clear API or automatic replay.
 */
internal object VerifiedCheckpointPreferences {
    private const val PREFS = "silentexec_verified_checkpoint_v1"
    private var store: VerifiedCheckpointStore? = null

    @Synchronized
    fun open(context: Context): VerifiedCheckpointStore {
        store?.let { return it }
        val prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return VerifiedCheckpointStore(SharedPreferencesCheckpointBackend(prefs)).also { store = it }
    }
}
