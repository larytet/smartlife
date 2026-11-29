package com.smartlife.relay.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface AuthRepository {
    val session: StateFlow<Session?>
    suspend fun sendCode(email: String): Result<Unit>
    suspend fun register(email: String, code: String, password: String): Result<Session>
    suspend fun login(email: String, password: String): Result<Session>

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
}

/** One way of reaching a device. Returns the state the device confirmed. */
interface DeviceTransport {
    suspend fun setSwitch(deviceId: String, on: Boolean): Boolean
}

/** A transport that also knows whether the device was recently seen on the local network. */
interface LanPort : DeviceTransport {
    fun lastSeenMs(deviceId: String): Long?
}
