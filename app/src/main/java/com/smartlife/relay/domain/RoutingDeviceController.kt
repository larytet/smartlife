package com.smartlife.relay.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout

/**
 * Sends commands over the LAN when the device was seen there recently, otherwise (or when the LAN attempt fails)
 * over the cloud. The state it publishes is the last *confirmed* state: a toggle is shown as pending until the
 * device answers, and reverts with an error when both transports fail.
 */
class RoutingDeviceController(
    private val cloud: DeviceTransport,
    private val lan: LanPort? = null,
    private val initial: (String) -> DeviceState,
    private val clock: () -> Long = System::currentTimeMillis,
    private val lanFreshMs: Long = 30_000,
    private val lanTimeoutMs: Long = 500,
    private val cloudTimeoutMs: Long = 8_000,
) : DeviceController {

    private val states = MutableStateFlow<Map<String, DeviceState>>(emptyMap())

    override fun state(deviceId: String): Flow<DeviceState> =
        states.map { it[deviceId] ?: initial(deviceId) }

    override suspend fun setSwitch(deviceId: String, on: Boolean) {
        val before = states.value[deviceId] ?: initial(deviceId)
        put(before.copy(pending = true, error = null))

        var transport = Transport.CLOUD
        var result: Result<Boolean>? = null

        val seen = lan?.lastSeenMs(deviceId)
        if (lan != null && seen != null && clock() - seen < lanFreshMs) {
            result = attempt { withTimeout(lanTimeoutMs) { lan.setSwitch(deviceId, on) } }
            if (result.isSuccess) transport = Transport.LAN
        }
        if (result == null || result.isFailure) {
            transport = Transport.CLOUD
            result = attempt { withTimeout(cloudTimeoutMs) { cloud.setSwitch(deviceId, on) } }
        }

        result.fold(
            onSuccess = { confirmed ->
                put(DeviceState(deviceId, confirmed, online = true, updatedAtMs = clock(), transport = transport))
            },
            onFailure = { e ->
                put(before.copy(pending = false, error = e.message?.takeIf { it.isNotBlank() } ?: "Command failed"))
            },
        )
    }

    private suspend fun attempt(block: suspend () -> Boolean): Result<Boolean> {
        val r = runCatching { block() }
        // A timeout is a normal failure, but a cancelled caller must stay cancelled.
        currentCoroutineContext().ensureActive()
        return r
    }

    /** Records a state learned from outside (a device list), unless a command is in flight for that device. */
    fun seed(state: DeviceState) = states.update { if (it[state.deviceId]?.pending == true) it else it + (state.deviceId to state) }

    private fun put(s: DeviceState) = states.update { it + (s.deviceId to s) }
}
