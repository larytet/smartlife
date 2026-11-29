package com.smartlife.relay.data.shared

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.smartlife.relay.domain.SharedDevice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Devices imported from share codes. The local key is a secret, so real implementations keep it encrypted. */
interface SharedDeviceStore {
    val devices: StateFlow<List<SharedDevice>>
    fun put(device: SharedDevice)
    fun rename(id: String, name: String)
    fun remove(id: String)
}

class MemorySharedDeviceStore(initial: List<SharedDevice> = emptyList()) : SharedDeviceStore {
    private val state = MutableStateFlow(initial)
    override val devices: StateFlow<List<SharedDevice>> = state.asStateFlow()
    override fun put(device: SharedDevice) { state.value = state.value.filterNot { it.id == device.id } + device }
    override fun rename(id: String, name: String) { state.value = state.value.map { if (it.id == id) it.copy(name = name) else it } }
    override fun remove(id: String) { state.value = state.value.filterNot { it.id == id } }
}

@Serializable
private data class Entry(val id: String, val key: String, val name: String)

/**
 * Keeps the list in private preferences, encrypted with an AES-GCM key that lives in the Android Keystore and never
 * leaves it. Backups are disabled for the app, so the file is not copied off the phone.
 */
class KeystoreSharedDeviceStore(context: Context) : SharedDeviceStore {
    private val prefs = context.applicationContext.getSharedPreferences("shared_devices", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val state = MutableStateFlow(load())
    override val devices: StateFlow<List<SharedDevice>> = state.asStateFlow()

    override fun put(device: SharedDevice) = save(state.value.filterNot { it.id == device.id } + device)
    override fun rename(id: String, name: String) = save(state.value.map { if (it.id == id) it.copy(name = name) else it })
    override fun remove(id: String) = save(state.value.filterNot { it.id == id })

    private fun save(list: List<SharedDevice>) {
        val plain = json.encodeToString(ListSerializer(Entry.serializer()), list.map { Entry(it.id, it.localKey, it.name) })
        prefs.edit().putString("blob", encrypt(plain.toByteArray())).apply()
        state.value = list
    }

    private fun load(): List<SharedDevice> = runCatching {
        val blob = prefs.getString("blob", null) ?: return emptyList()
        json.decodeFromString(ListSerializer(Entry.serializer()), String(decrypt(blob))).map { SharedDevice(it.id, it.key, it.name) }
    }.getOrDefault(emptyList())

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    private fun encrypt(data: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(data), Base64.NO_WRAP)
    }

    private fun decrypt(text: String): ByteArray {
        val raw = Base64.decode(text, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12)) }
        return c.doFinal(raw, 12, raw.size - 12)
    }

    private companion object { const val ALIAS = "smartlife-shared-devices" }
}
