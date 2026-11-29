package com.smartlife.relay.data.dev

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Developer aid: when switched on in Settings, every packet the app sends to or receives from a device (setup
 * hotspot or LAN) is recorded here and written to Logcat under the tag `SmartLifePackets`. Off by default, and nothing
 * is recorded while off. Frames are shown decrypted; Wi-Fi name and password, pairing token and keys are masked.
 */
object PacketLog {
    data class Entry(val timeMs: Long, val text: String)

    private const val MAX_ENTRIES = 300
    private val on = MutableStateFlow(false)
    private val items = MutableStateFlow<List<Entry>>(emptyList())

    /** Called with the new value when the user flips the switch, so it can be remembered. */
    @Volatile var persist: (Boolean) -> Unit = {}
    @Volatile var sink: (String) -> Unit = {}
    @Volatile var clock: () -> Long = System::currentTimeMillis

    val enabled: StateFlow<Boolean> = on.asStateFlow()
    val entries: StateFlow<List<Entry>> = items.asStateFlow()

    /** Sets the switch without calling [persist] (used when loading the saved value). */
    fun restore(value: Boolean) { on.value = value }

    fun setEnabled(value: Boolean) { on.value = value; persist(value) }
    fun clear() { items.value = emptyList() }

    /** [outgoing] true for a packet the app sent. [plain] is the decrypted payload, or null when there is none. */
    fun record(outgoing: Boolean, peer: String, type: Int, seq: Int, frameBytes: Int, plain: ByteArray?) {
        if (!on.value) return
        val line = "${if (outgoing) "->" else "<-"} $peer type=0x${type.toString(16)} seq=$seq bytes=$frameBytes " +
            (plain?.let { describe(it) } ?: "(no payload)")
        sink(line)
        items.update { (it + Entry(clock(), line)).takeLast(MAX_ENTRIES) }
    }

    /** Free-form line, for example "heard a broadcast". */
    fun note(text: String) {
        if (!on.value) return
        sink(text)
        items.update { (it + Entry(clock(), text)).takeLast(MAX_ENTRIES) }
    }

    private val secret = Regex("(\"(?:ssid|passwd|token|localKey|local_key|key|uuid|gwId)\"\\s*:\\s*\")[^\"]*(\")")

    /** JSON/text payloads are shown as text with secrets masked; anything else as a short hex preview. */
    fun describe(plain: ByteArray): String {
        if (plain.isEmpty()) return "(empty)"
        // Device replies start with a 4-byte return code, which may be raw bytes.
        val body = if (plain.size > 4 && plain.take(4).any { it.toInt() !in 32..126 }) plain.copyOfRange(4, plain.size) else plain
        val text = String(body, Charsets.UTF_8).trimEnd('\u0000')
        val printable = text.isNotEmpty() && text.all { it == '\n' || it == '\t' || it.code in 32..126 || it.code > 160 }
        return if (printable) secret.replace(text, "$1***$2").take(500)
        else "hex " + body.take(48).joinToString("") { "%02x".format(it) } + if (body.size > 48) "…(${body.size} bytes)" else ""
    }
}
