package com.smartlife.relay.data.shared

import com.smartlife.relay.data.tuya.MeterBreakerSpec
import com.smartlife.relay.data.tuya.ReportFormatter
import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.DeviceReport
import com.smartlife.relay.domain.DeviceTimer
import com.smartlife.relay.domain.DeviceTransport
import com.smartlife.relay.domain.Home
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.domain.LanPort
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.ReportItem
import com.smartlife.relay.domain.SharedDevice
import com.smartlife.relay.domain.SharingService
import com.smartlife.relay.domain.StatusRepository
import com.smartlife.relay.domain.TimerRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** Opens sessions to imported devices. [discover] and [open] are replaceable so tests need no network. */
class LanDirectory(
    private val store: SharedDeviceStore,
    private val discover: (Set<String>) -> Map<String, String>? = { null },
    private val open: (host: String, key: String) -> Lan35.Link = { h, k -> Lan35.Link.open(h, k) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    /** Wraps the broadcast listening, for example to hold Android's multicast lock. */
    private val whileListening: (() -> Map<String, String>) -> Map<String, String> = { it() },
    /** Looks up the device's current key (from the cloud, when keys are set); a stale saved key is replaced by it. */
    private val refreshKey: suspend (String) -> String? = { null },
    /** Addresses to try when no broadcast was heard: the devices that accept local connections on this network. */
    private val probeHosts: () -> List<String> = { emptyList() },
) {
    private val hosts = ConcurrentHashMap<String, String>()
    private val heard = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile var lastError: String? = null

    /** Links a push listener holds open. A device accepts few TCP connections, so requests use these before opening another. */
    private val live = ConcurrentHashMap<String, Lan35.Link>()
    internal fun attach(id: String, link: Lan35.Link) { live[id] = link }
    internal fun detach(id: String, link: Lan35.Link) { live.remove(id, link) }

    /** Runs [block] on the open push link when there is one, otherwise on a fresh session (see [resolve]). */
    suspend fun <T> withLink(id: String, block: (Lan35.Link) -> T): T = withContext(Dispatchers.IO) {
        live[id]?.let { link ->
            runCatching { block(link) }
                .onSuccess { lastError = null; return@withContext it }
                .onFailure { log("push link to $id failed (${it.javaClass.simpleName}); opening a new session") }
        }
        resolve(id) { host, key -> open(host, key).use(block) }
    }

    /** A new session the caller must close; looks the device up like [withLink] does. */
    suspend fun openLink(id: String): Lan35.Link = withContext(Dispatchers.IO) { resolve(id) { host, key -> open(host, key) } }

    /** Runs [attempt] with the device's address and key. A cached address that no longer answers is dropped and looked up again. */
    private fun <T> resolve(id: String, attempt: (host: String, key: String) -> T): T {
        val dev = store.devices.value.firstOrNull { it.id == id } ?: error("Unknown device")
        val result = runCatching {
            val cached = hosts[id]
            val viaCache = cached?.let { host ->
                runCatching { attempt(host, dev.localKey) }
                    .onFailure { log("cached address $host failed: ${it.message}") }.getOrNull()?.let { Holder(it) }
            }
            viaCache?.value ?: run {
                hosts.remove(id)
                heard.clear()
                val found = whileListening { discover(setOf(id)) ?: Lan35.discover(setOf(id), onHeard = { heard += it }) }
                val host = found[id] ?: probe(dev.localKey)?.also { log("found $id at $it by probing the network") } ?: run {
                    log("discovery: heard ${heard.size} device(s), none was $id")
                    error("Device not found on this Wi-Fi network (heard ${heard.size} Tuya device${if (heard.size == 1) "" else "s"}, " +
                        "none of them this one). Is the phone on the same Wi-Fi as the device?")
                }
                log("discovered $id at $host")
                hosts[id] = host
                try { attempt(host, dev.localKey) } catch (e: Exception) {
                    log("session with $host failed: ${e.javaClass.simpleName}: ${e.message}")
                    val fresh = runCatching { runBlocking { refreshKey(id) } }.getOrNull()
                    if (fresh != null && fresh != dev.localKey) {
                        log("the saved key was out of date; retrying with the current one")
                        store.put(dev.copy(localKey = fresh))
                        attempt(host, fresh)
                    } else {
                        throw IllegalStateException("Found the device at $host but could not talk to it: ${e.message ?: e.javaClass.simpleName}", e)
                    }
                }
            }
        }
        lastError = result.exceptionOrNull()?.let { it.message ?: "Could not reach the device" }
        return result.getOrThrow()
    }

    /** The first address that accepts a session with the device's key, for devices that send no discovery broadcast. */
    private fun probe(localKey: String): String? = probeHosts().firstOrNull { host ->
        runCatching { open(host, localKey).close() }
            .onFailure { log("probe $host: ${it.javaClass.simpleName}: ${it.message}") }.isSuccess
    }

    private class Holder<T>(val value: T)

    fun now() = clock()
}

/** Switches imported devices over the LAN. Reports success only with the state the device confirmed. */
class LanTransport(private val dir: LanDirectory, private val dp: String = "1") : LanPort {
    override fun lastSeenMs(deviceId: String): Long = dir.now()   // always try the LAN first; there is no other route

    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean = dir.withLink(deviceId) { link ->
        val code = link.control(buildJsonObject { put(dp, on) }, dir.now() / 1000)
        require(code == 0) { "The device rejected the command (code $code)" }
        (link.status(deviceId)[dp] as? JsonPrimitive)?.booleanOrNull ?: on
    }
}

/** The fallback route of an imported device does not exist, so it re-raises why the LAN attempt failed. */
class NoCloud(private val dir: LanDirectory) : DeviceTransport {
    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean =
        error(dir.lastError ?: "Device not reachable on the local network")
}

class SharedHomeRepository(private val store: SharedDeviceStore) : HomeRepository {
    private val home = Home("shared", "My devices", emptyList())
    override fun homes(): Flow<List<Home>> = flowOf(listOf(home))
    override fun devices(homeId: String): Flow<List<Device>> =
        store.devices.map { list -> list.map { Device(it.id, it.name, null, "kg", online = true) } }
    override suspend fun rename(deviceId: String, name: String) = store.rename(deviceId, name.trim().ifBlank { return })
    override suspend fun remove(deviceId: String) = store.remove(deviceId)
}

/** Live data points read over the LAN. The EARU metering breaker is named from [MeterBreakerSpec]; others are shown by number. */
class LanStatusRepository(
    private val dir: LanDirectory,
    private val clock: () -> Long = System::currentTimeMillis,
    private val push: LanUpdates? = null,
) : StatusRepository {
    override fun live(deviceId: String): Flow<DeviceReport> =
        push?.updates(deviceId)?.map { DeviceReport(items(it), clock()) } ?: kotlinx.coroutines.flow.emptyFlow()
    override fun pushing(deviceId: String): Boolean = push?.isUp(deviceId) == true

    override suspend fun report(deviceId: String): Result<DeviceReport> = runCatching {
        val dps = dir.withLink(deviceId) { it.status(deviceId) }
        DeviceReport(items(dps), clock())
    }

    internal fun items(dps: Map<String, JsonElement>): List<ReportItem> {
        // The metering breaker's numbers are named, scaled and given units; any other device shows plain numbers.
        val named = if (MeterBreakerSpec.matches(dps)) ReportFormatter.format(MeterBreakerSpec.points(dps)) else emptyList()
        val rest = dps.entries.filter { !(named.isNotEmpty() && MeterBreakerSpec.known(it.key)) }
            .sortedBy { it.key.toIntOrNull() ?: Int.MAX_VALUE }.map { (k, v) ->
                val p = v as? JsonPrimitive
                val text = p?.booleanOrNull?.let { if (it) "On" else "Off" } ?: p?.content ?: v.toString()
                if (k == "1") ReportItem("switch_1", "Relay", text) else ReportItem("dp_$k", "Data point $k", text)
            }
        return named + rest
    }
}

class NoTimers : TimerRepository {
    override fun timers(deviceId: String): Flow<List<DeviceTimer>> = flowOf(emptyList())
    override suspend fun save(timer: DeviceTimer): Result<Unit> = Result.failure(UnsupportedOperationException("Timers are not available for shared devices"))
    override suspend fun delete(timerId: String) = Unit
}

/** Pairing without keys: reports that keys are missing (devices can still arrive through share codes). */
class NoPairing : PairingService {
    override fun candidates(): Flow<PairCandidate> = kotlinx.coroutines.flow.emptyFlow()
    override fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> =
        flowOf(PairingEvent.Failed(PairFailure.NOT_SUPPORTED))
}

/** The sharing role of a phone without cloud keys: it can pass on what it imported, and import more. */
class StoreSharing(private val store: SharedDeviceStore) : SharingService {
    override val canImport = true
    override suspend fun export(deviceId: String): Result<SharedDevice> =
        store.devices.value.firstOrNull { it.id == deviceId }?.let { Result.success(it) }
            ?: Result.failure(IllegalStateException("This device is not known to the app"))
    override fun import(device: SharedDevice) = store.put(device)
}

/**
 * Sets a device up with the project keys the user entered (they give out the pairing token), then keeps the device and
 * its local key on this phone only. Without keys it reports that they are needed. The cloud is used for setup, not
 * for control.
 */
class KeyedPairing(
    private val keys: PairingKeys,
    private val store: SharedDeviceStore,
    private val cloudFor: (com.smartlife.relay.data.tuya.CloudConfig) -> com.smartlife.relay.data.tuya.TuyaCloud,
    private val hotspot: com.smartlife.relay.data.tuya.HotspotConnector,
    private val scanner: com.smartlife.relay.domain.WifiScanner,
    private val inner: (com.smartlife.relay.data.tuya.TuyaCloud) -> PairingService = {
        com.smartlife.relay.data.tuya.ApPairingService(it, hotspot, scanner)
    },
) : PairingService {
    // Looking for the setup hotspot needs no keys.
    override fun candidates(): Flow<PairCandidate> =
        com.smartlife.relay.data.tuya.ApPairingService(cloudFor(com.smartlife.relay.data.tuya.CloudConfig("", "")), hotspot, scanner).candidates()

    override fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> = kotlinx.coroutines.flow.flow {
        val config = keys.config.value
        if (config == null) { emit(PairingEvent.Failed(PairFailure.NEEDS_KEYS)); return@flow }
        val cloud = cloudFor(config)
        inner(cloud).pair(candidate, ssid, password).collect { event ->
            if (event is PairingEvent.Done) {
                val found = runCatching { cloud.devices().firstOrNull { it.id == event.device.id } }.getOrNull()
                val key = found?.localKey
                if (key.isNullOrBlank()) { emit(PairingEvent.Failed(PairFailure.CLOUD_ERROR)); return@collect }
                store.put(SharedDevice(event.device.id, key, event.device.name))
            }
            emit(event)
        }
    }
}

/** Finds the addresses on the phone's own Wi-Fi subnet that accept TCP connections on Tuya's local-control port. */
object LanProbe {
    fun hosts(port: Int = 6668, timeoutMs: Int = 600): List<String> {
        val mine = java.net.NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && it.name.startsWith("wlan") }
            .flatMap { it.interfaceAddresses }
            .firstOrNull { it.address is java.net.Inet4Address } ?: return emptyList()
        val ip = mine.address.address                 // the subnet is taken as the /24 around the phone, however wide the mask is
        val candidates = (1..254).map { n -> "${ip[0].toInt() and 255}.${ip[1].toInt() and 255}.${ip[2].toInt() and 255}.$n" }
            .filter { it != mine.address.hostAddress }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(64)
        try {
            return candidates.map { host ->
                pool.submit<String?> {
                    runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), timeoutMs); host } }.getOrNull()
                }
            }.mapNotNull { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
