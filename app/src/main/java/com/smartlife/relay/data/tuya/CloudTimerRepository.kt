package com.smartlife.relay.data.tuya

import com.smartlife.relay.domain.DeviceTimer
import com.smartlife.relay.domain.TimerKind
import com.smartlife.relay.domain.TimerRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/**
 * Shows the schedules the cloud holds for a device, including ones set in other apps. Read-only: creating or changing
 * a schedule here would make the cloud switch a real device, so that is not offered yet.
 */
class CloudTimerRepository(private val cloud: TuyaCloud, private val pollMs: Long = 30_000) : TimerRepository {

    override fun timers(deviceId: String): Flow<List<DeviceTimer>> = flow {
        var last: List<DeviceTimer> = emptyList()
        while (true) {
            try {
                last = cloud.schedules(deviceId).map { toTimer(deviceId, it) }
            } catch (e: CloudException) {
                // keep showing the last known list
            }
            emit(last)
            delay(pollMs)
        }
    }.distinctUntilChanged()

    override suspend fun save(timer: DeviceTimer): Result<Unit> =
        Result.failure(UnsupportedOperationException("Schedules are shown read-only. Change them in the app that created them"))

    override suspend fun delete(timerId: String) = Unit

    companion object {
        /** Tuya's `loops` has seven digits starting on Sunday; this app's weekday mask starts on Monday (bit 0). */
        fun weekdayMask(loops: String): Int =
            (0 until 7).filter { loops.getOrNull(it) == '1' }.fold(0) { mask, tuyaDay -> mask or (1 shl ((tuyaDay + 6) % 7)) }

        fun toTimer(deviceId: String, s: CloudSchedule): DeviceTimer {
            val (h, m) = s.time.split(":").map { it.toIntOrNull() ?: -1 }.let { it[0] to it.getOrElse(1) { -1 } }
            val mask = weekdayMask(s.loops)
            val kind = when (mask) {
                0 -> TimerKind.ONCE
                0x7F -> TimerKind.DAILY
                else -> TimerKind.WEEKLY
            }
            return DeviceTimer(s.id, deviceId, kind, turnOn = s.turnOn ?: true, minuteOfDay = h * 60 + m, weekdayMask = mask, enabled = s.enabled)
        }
    }
}
