package com.smartlife.relay.data.tuya

import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.Device
import com.smartlife.relay.domain.DeviceReport
import com.smartlife.relay.domain.DeviceTransport
import com.smartlife.relay.domain.Home
import com.smartlife.relay.domain.HomeRepository
import com.smartlife.relay.domain.Session
import com.smartlife.relay.domain.StatusRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/** The devices of the linked account, polled from the cloud. Names shown to the user come from a NameStore decorator. */
class CloudHomeRepository(
    private val cloud: TuyaCloud,
    private val pollMs: Long = 10_000,
    private val onDevices: (List<CloudDevice>) -> Unit = {},
) : HomeRepository {
    override fun homes(): Flow<List<Home>> = flowOf(listOf(Home("cloud", "My devices", emptyList())))

    override fun devices(homeId: String): Flow<List<Device>> = flow {
        var last: List<Device> = emptyList()
        while (true) {
            try {
                val list = cloud.devices()
                onDevices(list)
                last = list.map { Device(it.id, it.name, null, it.category, it.online) }
            } catch (e: CloudException) {
                // keep showing the last known list; the next poll retries
            }
            emit(last)
            delay(pollMs)
        }
    }.distinctUntilChanged()

    /** Names are local to this app, see NicknameHomeRepository. */
    override suspend fun rename(deviceId: String, name: String) = Unit

    /** Removing a device from the account is deliberately not offered by this app. */
    override suspend fun remove(deviceId: String) = Unit
}

class CloudDeviceTransport(private val cloud: TuyaCloud) : DeviceTransport {
    override suspend fun setSwitch(deviceId: String, on: Boolean): Boolean = try {
        cloud.setSwitch(deviceId, on)
    } catch (e: CloudException) {
        throw IllegalStateException(e.message ?: "The cloud rejected the command", e)
    }
}

class CloudStatusRepository(private val cloud: TuyaCloud, private val clock: () -> Long = System::currentTimeMillis) : StatusRepository {
    override suspend fun report(deviceId: String): Result<DeviceReport> = try {
        Result.success(DeviceReport(ReportFormatter.format(cloud.dataPoints(deviceId)), clock()))
    } catch (e: CloudException) {
        Result.failure(IllegalStateException(e.message ?: "Could not read the device status", e))
    }
}

/**
 * Single-user personal build: the project keys are the credential, so there is no sign-in. Anything that would create
 * or check an account says it is not available.
 */
class ProjectAuth(label: String = "Tuya project") : AuthRepository {
    override val session: StateFlow<Session?> = MutableStateFlow<Session?>(Session(label)).asStateFlow()
    private fun <T> unavailable(): Result<T> = Result.failure(UnsupportedOperationException("Sign-in is not used in this build"))
    override suspend fun sendCode(email: String) = unavailable<Unit>()
    override suspend fun register(email: String, code: String, password: String) = unavailable<Session>()
    override suspend fun login(email: String, password: String) = unavailable<Session>()
    override suspend fun loginWithGoogle(idToken: String, email: String?) = unavailable<Session>()
    override fun logout() = Unit
}

/** Builds share codes from the account's device list, which is where the local keys come from. */
class CloudSharing(private val cloud: TuyaCloud, private val names: com.smartlife.relay.domain.NameStore) : com.smartlife.relay.domain.SharingService {
    override val canImport = false

    override suspend fun export(deviceId: String): Result<com.smartlife.relay.domain.SharedDevice> = try {
        val d = cloud.devices().firstOrNull { it.id == deviceId }
        val key = d?.localKey
        if (d == null || key.isNullOrBlank()) Result.failure(IllegalStateException("The cloud did not return a local key for this device"))
        else Result.success(com.smartlife.relay.domain.SharedDevice(d.id, key, names.names.value[d.id] ?: d.name))
    } catch (e: CloudException) {
        Result.failure(IllegalStateException(e.message ?: "Could not read the device from the cloud", e))
    }

    override fun import(device: com.smartlife.relay.domain.SharedDevice) = throw UnsupportedOperationException("Import is not available in this build")
}
