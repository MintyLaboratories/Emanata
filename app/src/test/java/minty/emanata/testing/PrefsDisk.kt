package minty.emanata.testing

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences

/**
 * [base] with preferences of its own, told apart as they are in memory and on storage: with no room left
 * ([full]) a change stays in memory only, as on Android, and is gone once the app ends ([restart]). Every read
 * and write is [heard] before it is made. No listener is told.
 */
class PrefsDisk(base: Context) : ContextWrapper(base) {
    private val files = HashMap<String, Store>()

    @Volatile
    var full = false

    @Volatile
    var heard: () -> Unit = {}

    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = synchronized(files) { files.getOrPut(name, ::Store) }

    /** The app ends and starts: only what is on storage is left. */
    fun restart() = synchronized(files) { files.values.forEach { it.memory = it.stored } }

    /** All is gone, as the app is installed anew. */
    fun wipe() = synchronized(files) {
        files.values.forEach {
            it.memory = emptyMap()
            it.stored = emptyMap()
        }
    }

    private inner class Store : SharedPreferences {
        @Volatile
        var memory: Map<String, Any> = emptyMap()

        @Volatile
        var stored: Map<String, Any> = emptyMap()

        private fun now(): Map<String, Any> {
            heard()
            return memory
        }

        override fun getAll(): Map<String, *> = HashMap(now())
        override fun getString(key: String?, default: String?): String? = now()[key] as String? ?: default

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, default: Set<String>?): Set<String>? = now()[key] as Set<String>? ?: default
        override fun getInt(key: String?, default: Int): Int = now()[key] as Int? ?: default
        override fun getLong(key: String?, default: Long): Long = now()[key] as Long? ?: default
        override fun getFloat(key: String?, default: Float): Float = now()[key] as Float? ?: default
        override fun getBoolean(key: String?, default: Boolean): Boolean = now()[key] as Boolean? ?: default
        override fun contains(key: String?): Boolean = key in now()
        override fun edit(): SharedPreferences.Editor = Edit()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class Edit : SharedPreferences.Editor {
            private var clears = false
            private val changes = HashMap<String, Any?>()

            private fun put(key: String?, value: Any?): SharedPreferences.Editor {
                changes[key!!] = value
                return this
            }

            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: Set<String>?) = put(key, values?.toSet())
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = put(key, null)
            override fun clear(): SharedPreferences.Editor {
                clears = true
                return this
            }

            override fun apply() {
                commit()
            }

            override fun commit(): Boolean {
                heard()
                synchronized(this@Store) {
                    val next = HashMap(if (clears) emptyMap() else memory)
                    for ((k, v) in changes) if (v == null) next.remove(k) else next[k] = v
                    memory = next
                    if (full) return false
                    stored = next
                    return true
                }
            }
        }
    }
}
