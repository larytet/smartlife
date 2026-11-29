package com.smartlife.relay.data

import android.content.Context
import com.smartlife.relay.domain.NameStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** [NameStore] kept in this app's private SharedPreferences. */
class PrefsNameStore(context: Context) : NameStore {
    private val prefs = context.applicationContext.getSharedPreferences("device_names", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap())
    override val names: StateFlow<Map<String, String>> = state.asStateFlow()

    override fun set(deviceId: String, name: String?) {
        val clean = name?.trim().orEmpty()
        prefs.edit().apply { if (clean.isEmpty()) remove(deviceId) else putString(deviceId, clean) }.apply()
        state.value = if (clean.isEmpty()) state.value - deviceId else state.value + (deviceId to clean)
    }
}

/** In-memory [NameStore] for tests. */
class MemoryNameStore(initial: Map<String, String> = emptyMap()) : NameStore {
    private val state = MutableStateFlow(initial)
    override val names: StateFlow<Map<String, String>> = state.asStateFlow()
    override fun set(deviceId: String, name: String?) {
        val clean = name?.trim().orEmpty()
        state.value = if (clean.isEmpty()) state.value - deviceId else state.value + (deviceId to clean)
    }
}
