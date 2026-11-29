package com.smartlife.relay.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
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
    /** When set, [state] also follows what the device pushes, so a change made elsewhere shows without polling. */
    private val push: PushPort? = null,
) : DeviceController {

    private val states = MutableStateFlow<Map<String, DeviceState>>(emptyMap())

    /** The value each device is being switched to right now, to recognise it when the device pushes it back. */
    private val sending = ConcurrentHashMap<String, Boolean>()

    override fun state(deviceId: String): Flow<DeviceState> {
        val own = states.map { it[deviceId] ?: initial(deviceId) }
        val pushed = push ?: return own
        return channelFlow {
            launch { pushed.relay(deviceId).catch { }.collect { applyPush(deviceId, it) } }
            own.collect { send(it) }
        }
    }

    private fun applyPush(deviceId: String, on: Boolean) = states.update { m ->
        val cur = m[deviceId] ?: initial(deviceId)
        val answered = cur.pending && sending[deviceId] == on
        m + (deviceId to cur.copy(on = on, online = true, updatedAtMs = clock(), transport = Transport.LAN,
            pending = cur.pending && !answered, error = if (answered) null else cur.error))
    }

    override suspend fun setSwitch(deviceId: String, on: Boolean) {
        val before = states.value[deviceId] ?: initial(deviceId)
        put(before.copy(pending = true, error = null))
        sending[deviceId] = on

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

        sending.remove(deviceId)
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
