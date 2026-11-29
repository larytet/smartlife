package com.smartlife.relay.data.shared

import android.content.Context
import com.smartlife.relay.data.tuya.CloudConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The Tuya project keys used to set up new devices: the ones typed in Settings (kept encrypted) if any, otherwise the
 * default compiled into the app. Neither is used to control devices.
 */
interface PairingKeys {
    /** The keys in effect, or null when there are none. */
    val config: StateFlow<CloudConfig?>

    /** True when [config] was entered by the user rather than built in. */
    val custom: StateFlow<Boolean>
    fun save(config: CloudConfig)

    /** Forgets the typed-in keys and goes back to the built-in default. */
    fun clear()
}

class MemoryPairingKeys(private val default: CloudConfig? = null, saved: CloudConfig? = null) : PairingKeys {
    private val state = MutableStateFlow(saved ?: default)
    private val isCustom = MutableStateFlow(saved != null)
    override val config: StateFlow<CloudConfig?> = state.asStateFlow()
    override val custom: StateFlow<Boolean> = isCustom.asStateFlow()
    override fun save(config: CloudConfig) { state.value = config; isCustom.value = true }
    override fun clear() { state.value = default; isCustom.value = false }
}

@Serializable
private data class Stored(val id: String, val secret: String, val region: String)

class KeystorePairingKeys(context: Context, private val default: CloudConfig? = null) : PairingKeys {
    private val prefs = context.applicationContext.getSharedPreferences("pairing_keys", Context.MODE_PRIVATE)
    private val box = SecretBox("smartlife-pairing-keys")
    private val saved = load()
    private val state = MutableStateFlow(saved ?: default?.takeIf { it.isConfigured })
    private val isCustom = MutableStateFlow(saved != null)
    override val config: StateFlow<CloudConfig?> = state.asStateFlow()
    override val custom: StateFlow<Boolean> = isCustom.asStateFlow()

    override fun save(config: CloudConfig) {
        val text = Json.encodeToString(Stored.serializer(), Stored(config.accessId, config.accessSecret, config.region))
        prefs.edit().putString("blob", box.encrypt(text.toByteArray())).apply()
        state.value = config
        isCustom.value = true
    }

    override fun clear() {
        prefs.edit().remove("blob").apply()
        state.value = default?.takeIf { it.isConfigured }
        isCustom.value = false
    }

    private fun load(): CloudConfig? = runCatching {
        val blob = prefs.getString("blob", null) ?: return null
        Json.decodeFromString(Stored.serializer(), String(box.decrypt(blob))).let { CloudConfig(it.id, it.secret, it.region) }
    }.getOrNull()?.takeIf { it.isConfigured }
}
