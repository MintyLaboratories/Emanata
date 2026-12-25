package minty.emanata.data

import android.content.SharedPreferences

/**
 * The texts in [stored]. What a thread changes in [atOnce] is seen by that thread alone and stored together
 * as it ends: another thread reading meanwhile, or an app stopped in between, finds all of it or none.
 */
internal class WholeWrites(private val stored: SharedPreferences) {
    /** What the current thread changed in [atOnce], by key; null outside it. */
    private val changed = ThreadLocal<HashMap<String, String>?>()

    fun getString(key: String, default: String?): String? = changed.get()?.get(key) ?: stored.getString(key, default)

    fun edit() = Edit()

    fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = stored.registerOnSharedPreferenceChangeListener(listener)

    fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = stored.unregisterOnSharedPreferenceChangeListener(listener)

    /** Runs [block] and stores what it changed; nothing when it throws. One inside another ends with that. */
    inline fun <T> atOnce(block: () -> T): T {
        if (!begin()) return block()
        try {
            return block()
        } catch (e: Throwable) {
            drop()
            throw e
        } finally {
            end()
        }
    }

    /** False within an [atOnce] of this thread already. */
    fun begin(): Boolean = (changed.get() == null).also { if (it) changed.set(HashMap()) }

    fun drop() = changed.get()!!.clear()

    fun end() {
        val all = changed.get()!!
        changed.remove()
        if (all.isNotEmpty()) editor(all).apply()
    }

    private fun editor(changes: Map<String, String>) = stored.edit().also { e -> for ((key, text) in changes) e.putString(key, text) }

    inner class Edit {
        private val changes = HashMap<String, String>()

        fun putString(key: String, text: String): Edit {
            changes[key] = text
            return this
        }

        /** Stores the changes with the others of [atOnce], outside it now. */
        fun apply() {
            changed.get()?.putAll(changes) ?: editor(changes).apply()
        }

        /** Stores the changes and all there were before; false when that fails. Not for use in [atOnce]. Blocking. */
        fun commit(): Boolean = editor(changes).commit()
    }
}
