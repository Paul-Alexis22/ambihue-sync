package io.github.doc_clemens.ambihue

import android.content.SharedPreferences

/**
 * Thread-safe in-memory [SharedPreferences] test double supporting full read/write semantics
 * and notifying registered [SharedPreferences.OnSharedPreferenceChangeListener]s on commit/apply.
 */
class InMemorySharedPreferences : SharedPreferences {
    private val data = LinkedHashMap<String, Any?>()
    private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

    @Synchronized
    override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

    @Synchronized
    override fun getString(key: String?, defValue: String?): String? {
        if (key == null || !data.containsKey(key)) return defValue
        return data[key] as? String ?: defValue
    }

    @Synchronized
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
        if (key == null || !data.containsKey(key)) return defValues
        val v = data[key] as? Set<String> ?: return defValues
        return LinkedHashSet(v)
    }

    @Synchronized
    override fun getInt(key: String?, defValue: Int): Int {
        if (key == null || !data.containsKey(key)) return defValue
        return data[key] as? Int ?: defValue
    }

    @Synchronized
    override fun getLong(key: String?, defValue: Long): Long {
        if (key == null || !data.containsKey(key)) return defValue
        return data[key] as? Long ?: defValue
    }

    @Synchronized
    override fun getFloat(key: String?, defValue: Float): Float {
        if (key == null || !data.containsKey(key)) return defValue
        return data[key] as? Float ?: defValue
    }

    @Synchronized
    override fun getBoolean(key: String?, defValue: Boolean): Boolean {
        if (key == null || !data.containsKey(key)) return defValue
        return data[key] as? Boolean ?: defValue
    }

    @Synchronized
    override fun contains(key: String?): Boolean = key != null && data.containsKey(key)

    override fun edit(): SharedPreferences.Editor = InMemoryEditor()

    @Synchronized
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        if (listener != null) listeners.add(listener)
    }

    @Synchronized
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
        if (listener != null) listeners.remove(listener)
    }

    @Synchronized
    fun putRawForTest(key: String, value: Any?) {
        data[key] = value
    }

    private fun applyChanges(clearAll: Boolean, ops: Map<String, Any?>, removals: Set<String>) {
        val changedKeys = ArrayList<String>()
        val snapshotListeners: List<SharedPreferences.OnSharedPreferenceChangeListener>
        synchronized(this) {
            if (clearAll) {
                changedKeys.addAll(data.keys)
                data.clear()
            }
            for (key in removals) {
                if (data.containsKey(key)) {
                    data.remove(key)
                    if (key !in changedKeys) changedKeys.add(key)
                }
            }
            for ((key, value) in ops) {
                val existed = data.containsKey(key)
                val prev = data[key]
                if (value == null) {
                    if (existed) {
                        data.remove(key)
                        if (key !in changedKeys) changedKeys.add(key)
                    }
                } else {
                    data[key] = value
                    if (!existed || prev != value) {
                        if (key !in changedKeys) changedKeys.add(key)
                    }
                }
            }
            snapshotListeners = listeners.toList()
        }
        for (k in changedKeys) {
            for (l in snapshotListeners) {
                l.onSharedPreferenceChanged(this, k)
            }
        }
    }

    private inner class InMemoryEditor : SharedPreferences.Editor {
        private var clearAll = false
        private val ops = LinkedHashMap<String, Any?>()
        private val removals = LinkedHashSet<String>()

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) { removals.remove(key); ops[key] = value }
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) { removals.remove(key); ops[key] = values?.let { LinkedHashSet(it) } }
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) { removals.remove(key); ops[key] = value }
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) { removals.remove(key); ops[key] = value }
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) { removals.remove(key); ops[key] = value }
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) { removals.remove(key); ops[key] = value }
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) { ops.remove(key); removals.add(key) }
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearAll = true
            ops.clear()
            removals.clear()
        }

        override fun commit(): Boolean {
            applyChanges(clearAll, ops.toMap(), removals.toSet())
            return true
        }

        override fun apply() {
            applyChanges(clearAll, ops.toMap(), removals.toSet())
        }
    }
}
