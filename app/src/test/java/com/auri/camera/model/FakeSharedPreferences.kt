package com.auri.camera.model

import android.content.SharedPreferences

/**
 * Pure-JVM in-memory [SharedPreferences] implementation for deterministic unit tests without Robolectric.
 */
class FakeSharedPreferences : SharedPreferences {
    private val map = LinkedHashMap<String, Any?>()
    private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)

    override fun getString(key: String, defValue: String?): String? =
        (map[key] as? String) ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        (map[key] as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(key: String, defValue: Int): Int =
        (map[key] as? Int) ?: defValue

    override fun getLong(key: String, defValue: Long): Long =
        (map[key] as? Long) ?: defValue

    override fun getFloat(key: String, defValue: Float): Float =
        (map[key] as? Float) ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        (map[key] as? Boolean) ?: defValue

    override fun contains(key: String): Boolean = map.containsKey(key)

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        if (listener != null) listeners.add(listener)
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        if (listener != null) listeners.remove(listener)
    }

    private inner class FakeEditor : SharedPreferences.Editor {
        private var clearFirst = false
        private val pending = LinkedHashMap<String, Any?>()
        private val removals = LinkedHashSet<String>()

        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            if (value == null) removals.add(key) else { removals.remove(key); pending[key] = value }
            return this
        }

        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
            if (values == null) removals.add(key) else { removals.remove(key); pending[key] = LinkedHashSet(values) }
            return this
        }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor {
            removals.remove(key); pending[key] = value; return this
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor {
            removals.remove(key); pending[key] = value; return this
        }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
            removals.remove(key); pending[key] = value; return this
        }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
            removals.remove(key); pending[key] = value; return this
        }

        override fun remove(key: String): SharedPreferences.Editor {
            pending.remove(key); removals.add(key); return this
        }

        override fun clear(): SharedPreferences.Editor {
            clearFirst = true; pending.clear(); removals.clear(); return this
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            val changed = LinkedHashSet<String>()
            if (clearFirst) {
                changed.addAll(map.keys)
                map.clear()
            }
            for (k in removals) {
                if (map.remove(k) != null) changed.add(k)
            }
            for ((k, v) in pending) {
                map[k] = v
                changed.add(k)
            }
            for (listener in listeners.toList()) {
                for (k in changed) {
                    listener.onSharedPreferenceChanged(this@FakeSharedPreferences, k)
                }
            }
        }
    }
}
