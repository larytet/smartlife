package com.smartlife.relay.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface AuthRepository {
    val session: StateFlow<Session?>
    suspend fun sendCode(email: String): Result<Unit>
    suspend fun register(email: String, code: String, password: String): Result<Session>
    suspend fun login(email: String, password: String): Result<Session>

    /** E-mails a code for resetting a forgotten password. */
    suspend fun sendResetCode(email: String): Result<Unit> = Result.failure(UnsupportedOperationException("Password reset is not available"))
    suspend fun resetPassword(email: String, code: String, newPassword: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("Password reset is not available"))

    /** Signs in with a Google ID token obtained on the device (Credential Manager). */
    suspend fun loginWithGoogle(idToken: String, email: String?): Result<Session>
    fun logout()
}

interface HomeRepository {
    fun homes(): Flow<List<Home>>
    fun devices(homeId: String): Flow<List<Device>>
    suspend fun rename(deviceId: String, name: String)
    suspend fun remove(deviceId: String)
}

interface DeviceController {
    fun state(deviceId: String): Flow<DeviceState>
    suspend fun setSwitch(deviceId: String, on: Boolean)
}

interface TimerRepository {
    fun timers(deviceId: String): Flow<List<DeviceTimer>>
    suspend fun save(timer: DeviceTimer): Result<Unit>
    suspend fun delete(timerId: String)
}

interface PairingService {
    /** Wi-Fi/cloud-visible candidates; BLE candidates are added by the UI from the platform scanner. */
    fun candidates(): Flow<PairCandidate>
    fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent>

    /** True when [candidates] already includes devices found over Bluetooth that [pair] can set up. */
    val bluetoothPairing: Boolean get() = false
}

/** One way of reaching a device. Returns the state the device confirmed. */
interface DeviceTransport {
    suspend fun setSwitch(deviceId: String, on: Boolean): Boolean
}

/** A transport that also knows whether the device was recently seen on the local network. */
interface LanPort : DeviceTransport {
    fun lastSeenMs(deviceId: String): Long?
}

/** State a device sends by itself, without being asked. */
interface PushPort {
    /** The relay state each time the device reports it. Collecting keeps a connection to the device open. */
    fun relay(deviceId: String): Flow<Boolean>

    /** True while the connection is open, so asking the device again would add nothing. */
    fun isUp(deviceId: String): Boolean
}

/** Lists nearby Wi-Fi networks, for picking the home network during pairing. */
interface WifiScanner {
    suspend fun scan(): Result<List<WifiNetwork>>

    /** The name of the network the phone is on now, or null when unknown, not on Wi-Fi, or not allowed to read it. */
    suspend fun currentSsid(): String? = null
}

/** What a device last reported: relay state and, for meters, voltage, current, power, energy and temperature. */
interface StatusRepository {
    suspend fun report(deviceId: String): Result<DeviceReport>

    /** Reports the device pushes by itself; empty when it cannot. Collecting keeps a connection open. */
    fun live(deviceId: String): Flow<DeviceReport> = kotlinx.coroutines.flow.emptyFlow()

    /** True while [live] is connected, so [report] need not be polled. */
    fun pushing(deviceId: String): Boolean = false
}

/** Names shown in the app. Stored on the phone only; nothing is written to the device or to the cloud account. */
interface NameStore {
    val names: StateFlow<Map<String, String>>
    /** A blank or null [name] removes the nickname, so the original name is shown again. */
    fun set(deviceId: String, name: String?)
}

/** Hands a device to another phone, or accepts one from another phone, as a [SharedDevice]. */
interface SharingService {
    /** False in the build that holds the cloud account: it shares its devices but does not import any. */
    val canImport: Boolean

    /** Builds what the other phone needs. Fails when this app does not hold the device's key. */
    suspend fun export(deviceId: String): Result<SharedDevice>

    /** Accepts a device from another phone, so it shows in the list and is controlled over the local network. */
    fun import(device: SharedDevice)
}
