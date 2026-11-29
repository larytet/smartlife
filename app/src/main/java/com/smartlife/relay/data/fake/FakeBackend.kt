package com.smartlife.relay.data.fake

import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.DeviceReport
import com.smartlife.relay.domain.ReportItem
import com.smartlife.relay.domain.StatusRepository
import com.smartlife.relay.domain.DeviceState
import com.smartlife.relay.domain.DeviceTimer
import com.smartlife.relay.domain.DeviceTransport
import com.smartlife.relay.domain.Home
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.Room
import com.smartlife.relay.domain.Session
import com.smartlife.relay.domain.TimerRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * In-memory stand-in for the Tuya cloud: accounts, homes, devices, timers, pairing and relay switching.
 * Latency and failures are scriptable so UI tests can exercise slow and broken paths.
 *
 * Fake rules: the verification code is always [VERIFICATION_CODE]; any registered e-mail can sign in with the
 * password it registered with; [DEMO_EMAIL] / [DEMO_PASSWORD] always exists.
 */
class FakeBackend(
    var latencyMs: Long = 150,
    /** When true every relay command fails with "Cloud unreachable". */
    var failCommands: Boolean = false,
    seedDevices: List<Device> = emptyList(),
    seedOn: Map<String, Boolean> = emptyMap(),
    seedRooms: List<Room> = emptyList(),
    /** Candidates [pair] will accept. Anything else (e.g. a real Bluetooth device) is refused. */
    private val scriptedCandidates: List<PairCandidate> = emptyList(),
) : AuthRepository, HomeRepository, TimerRepository, PairingService, DeviceTransport, StatusRepository {

    companion object {
        const val VERIFICATION_CODE = "123456"
        const val DEMO_EMAIL = "demo@smartlife.test"
        const val DEMO_PASSWORD = "demo-password"
        const val HOME_ID = "home-1"

        /** Sample data for tests and screenshots. The shipped app starts empty. */
        fun demo(latencyMs: Long = 150) = FakeBackend(
            latencyMs = latencyMs,
            seedDevices = listOf(
                Device("dev-relay", "WiFi relay", "r-living", "Switch", online = true),
                Device("dev-lamp", "Desk lamp", "r-bed", "Switch", online = true),
                Device("dev-garage", "Garage relay", null, "Switch", online = false),
            ),
            seedOn = mapOf("dev-relay" to false, "dev-lamp" to true, "dev-garage" to false),
            seedRooms = listOf(Room("r-living", "Living room"), Room("r-bed", "Bedroom")),
            scriptedCandidates = listOf(
                PairCandidate("cand-1", "Smart Plug (Wi-Fi)", "Wi-Fi"),
                PairCandidate("cand-2", "WiFi relay 2ch", "Wi-Fi"),
            ),
        )
    }

    // ---- auth ----
    private val accounts = mutableMapOf(DEMO_EMAIL to DEMO_PASSWORD)
    private val _session = MutableStateFlow<Session?>(null)
    override val session: StateFlow<Session?> = _session.asStateFlow()

    override suspend fun sendCode(email: String): Result<Unit> {
        delay(latencyMs)
        return if (isEmail(email)) Result.success(Unit) else Result.failure(IllegalArgumentException("Enter a valid e-mail address"))
    }

    override suspend fun register(email: String, code: String, password: String): Result<Session> {
        delay(latencyMs)
        return when {
            !isEmail(email) -> fail("Enter a valid e-mail address")
            code != VERIFICATION_CODE -> fail("The verification code is wrong")
            password.isEmpty() -> fail("Enter a password")
            email in accounts -> fail("This e-mail is already registered")
            else -> {
                accounts[email] = password
                Session(email).also { _session.value = it }.let { Result.success(it) }
            }
        }
    }

    override suspend fun login(email: String, password: String): Result<Session> {
        delay(latencyMs)
        return if (accounts[email] == password && password.isNotEmpty()) {
            Result.success(Session(email).also { _session.value = it })
        } else fail("E-mail or password is wrong")
    }

    override suspend fun sendResetCode(email: String): Result<Unit> = sendCode(email)

    override suspend fun resetPassword(email: String, code: String, newPassword: String): Result<Unit> {
        delay(latencyMs)
        if (code != VERIFICATION_CODE) return fail("Wrong verification code")
        if (email !in accounts) return fail("No account with this e-mail")
        accounts[email] = newPassword
        return Result.success(Unit)
    }

    /** Fake rule: any non-blank token signs in; the account is created on first use. */
    override suspend fun loginWithGoogle(idToken: String, email: String?): Result<Session> {
        delay(latencyMs)
        if (idToken.isBlank()) return fail("Google sign-in returned no token")
        val address = email?.takeIf { it.isNotBlank() } ?: "google.user@example.com"
        accounts.putIfAbsent(address, "")   // empty password: this account can only sign in with Google
        return Result.success(Session(address).also { _session.value = it })
    }

    override fun logout() { _session.value = null }

    private fun isEmail(s: String) = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(s)
    private fun <T> fail(msg: String): Result<T> = Result.failure(IllegalArgumentException(msg))

    // ---- homes and devices ----
    private val rooms = seedRooms
    private val devices = MutableStateFlow(seedDevices)
    private val relayOn = seedOn.toMutableMap()

    override fun homes(): Flow<List<Home>> = MutableStateFlow(listOf(Home(HOME_ID, "My Home", rooms)))

    override fun devices(homeId: String): Flow<List<Device>> = devices

    override suspend fun rename(deviceId: String, name: String) {
        if (name.isBlank()) return
        delay(latencyMs)
        devices.update { list -> list.map { if (it.id == deviceId) it.copy(name = name) else it } }
    }

    override suspend fun remove(deviceId: String) {
        delay(latencyMs)
        devices.update { list -> list.filterNot { it.id == deviceId } }
    }

    fun initialState(deviceId: String): DeviceState {
        val d = devices.value.firstOrNull { it.id == deviceId }
        return DeviceState(deviceId, relayOn[deviceId] ?: false, d?.online ?: false, updatedAtMs = System.currentTimeMillis())
    }

    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean {
        delay(latencyMs)
        if (failCommands) error("Cloud unreachable")
        val d = devices.value.firstOrNull { it.id == deviceId } ?: error("Unknown device")
        if (!d.online) error("Device is offline")
        relayOn[deviceId] = on
        return on
    }

    // ---- reported status ----
    /** Fixed sample readings for the demo fixture's devices; the empty default backend has no devices to report on. */
    override suspend fun report(deviceId: String): Result<DeviceReport> {
        delay(latencyMs)
        val d = devices.value.firstOrNull { it.id == deviceId } ?: return Result.failure(IllegalArgumentException("Unknown device"))
        if (!d.online) return Result.failure(IllegalStateException("The device is offline"))
        return Result.success(DeviceReport(listOf(
            ReportItem("switch", "Relay", if (relayOn[deviceId] == true) "On" else "Off"),
            ReportItem("cur_power", "Power", "25.4 W"),
            ReportItem("cur_voltage", "Voltage", "230.1 V"),
            ReportItem("cur_current", "Current", "120 mA"),
            ReportItem("add_ele", "Energy used", "1.234 kWh"),
            ReportItem("temp_value", "Temperature", "27 \u2103"),
            ReportItem("fault", "Faults", "None"),
        ), System.currentTimeMillis()))
    }

    // ---- timers ----
    private val timers = MutableStateFlow<List<DeviceTimer>>(emptyList())

    override fun timers(deviceId: String): Flow<List<DeviceTimer>> =
        timers.map { all -> all.filter { it.deviceId == deviceId } }

    override suspend fun save(timer: DeviceTimer): Result<Unit> {
        timer.validate()?.let { return fail(it) }
        delay(latencyMs)
        timers.update { all -> all.filterNot { it.id == timer.id } + timer }
        return Result.success(Unit)
    }

    override suspend fun delete(timerId: String) {
        delay(latencyMs)
        timers.update { all -> all.filterNot { it.id == timerId } }
    }

    // ---- pairing ----
    override fun candidates(): Flow<PairCandidate> = flow {
        for (c in scriptedCandidates) { delay(400); emit(c) }
    }

    /**
     * Fake rules: only scripted candidates can be paired (real Bluetooth finds are refused, since nothing here can
     * talk to a device); password "wrong" is rejected and an SSID ending in "-5G" fails.
     */
    override fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> = flow {
        if (scriptedCandidates.none { it.id == candidate.id }) {
            emit(PairingEvent.Failed(PairFailure.NOT_SUPPORTED)); return@flow
        }
        emit(PairingEvent.Progress("Connecting to device", 10))
        delay(300)
        when {
            ssid.endsWith("-5G") -> { emit(PairingEvent.Failed(PairFailure.FIVE_GHZ)); return@flow }
            password == "wrong" -> { delay(300); emit(PairingEvent.Failed(PairFailure.WRONG_WIFI_PASSWORD)); return@flow }
        }
        emit(PairingEvent.Progress("Sending Wi-Fi credentials", 40))
        delay(300)
        emit(PairingEvent.Progress("Registering with the cloud", 75))
        delay(300)
        val device = Device("dev-${candidate.id}", candidate.name, null, "Switch", online = true)
        relayOn[device.id] = false
        devices.update { it + device }
        emit(PairingEvent.Done(device))
    }
}
