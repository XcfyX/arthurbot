package dev.mibot.runtime

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 默认本体是实车（simulateBody=false），写盘用 commit 且同步可见。
 *
 * 所有 preferences 都是纯内存 fake：这里断言的是偏好层的选择与持久化语义，不是设备证据。
 */
class SimulatedBodyPreferenceTest {
    @Test
    fun emptyPreferencesSelectRealBody() {
        val prefs = FakeSharedPreferences()
        assertFalse(SimulatedBodyPreference.simulationSelected(prefs))
    }

    @Test
    fun setAndReadBackBothDirections() {
        val prefs = FakeSharedPreferences()
        assertTrue(SimulatedBodyPreference.setSimulationSelected(prefs, true))
        assertTrue(SimulatedBodyPreference.simulationSelected(prefs))
        assertTrue(SimulatedBodyPreference.setSimulationSelected(prefs, false))
        assertFalse(SimulatedBodyPreference.simulationSelected(prefs))
        assertEquals("commit() 同步落盘", 2, prefs.commitCount)
        assertEquals("禁用 apply()", 0, prefs.applyCount)
    }

    @Test
    fun leftoverRealCountGoalKeyDoesNotChangeTheDefault() {
        val prefs = FakeSharedPreferences(mapOf("realCountGoal" to 3))
        assertFalse("残留键不影响本体选择", SimulatedBodyPreference.simulationSelected(prefs))
        assertTrue(SimulatedBodyPreference.setSimulationSelected(prefs, true))
        assertTrue(SimulatedBodyPreference.simulationSelected(prefs))
        assertTrue("commit() 成功即返回 true", SimulatedBodyPreference.setSimulationSelected(prefs, false))
        assertFalse(SimulatedBodyPreference.simulationSelected(prefs))
        assertEquals(2, prefs.commitCount)
        assertEquals(0, prefs.applyCount)
    }

    private class FakeSharedPreferences(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        private val values = LinkedHashMap(initial)
        var commitCount = 0
        var applyCount = 0

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        private inner class FakeEditor : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor =
                apply { staged[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
                apply { staged[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { staged[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removals.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                commitCount++
                write()
                return true
            }

            override fun apply() {
                applyCount++
                write()
            }

            private fun write() {
                if (clearAll) values.clear()
                removals.forEach { values.remove(it) }
                values.putAll(staged)
            }
        }
    }
}
