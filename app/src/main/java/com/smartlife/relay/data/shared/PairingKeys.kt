package com.smartlife.relay.data.shared

import android.content.Context
import com.smartlife.relay.data.tuya.CloudConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The Tuya project keys the user typed in, needed only to set up new devices. Kept encrypted; nothing is compiled in. */
interface PairingKeys {
    val config: StateFlow<CloudConfig?>
    fun save(config: CloudConfig)
    fun clear()
}

class MemoryPairingKeys(initial: CloudConfig? = null) : PairingKeys {
    private val state = MutableStateFlow(initial)
    override val config: StateFlow<CloudConfig?> = state.asStateFlow()
    override fun save(config: CloudConfig) { state.value = config }
    override fun clear() { state.value = null }
}

@Serializable
private data class Stored(val id: String, val secret: String, val region: String)

class KeystorePairingKeys(context: Context) : PairingKeys {
    private val prefs = context.applicationContext.getSharedPreferences("pairing_keys", Context.MODE_PRIVATE)
    private val box = SecretBox("smartlife-pairing-keys")
    private val state = MutableStateFlow(load())
    override val config: StateFlow<CloudConfig?> = state.asStateFlow()

    override fun save(config: CloudConfig) {
        val text = Json.encodeToString(Stored.serializer(), Stored(config.accessId, config.accessSecret, config.region))
        prefs.edit().putString("blob", box.encrypt(text.toByteArray())).apply()
        state.value = config
    }

    override fun clear() { prefs.edit().remove("blob").apply(); state.value = null }

    private fun load(): CloudConfig? = runCatching {
        val blob = prefs.getString("blob", null) ?: return null
        Json.decodeFromString(Stored.serializer(), String(box.decrypt(blob))).let { CloudConfig(it.id, it.secret, it.region) }
    }.getOrNull()?.takeIf { it.isConfigured }
}
