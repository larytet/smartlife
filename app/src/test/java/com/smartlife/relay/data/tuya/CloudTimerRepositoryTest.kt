package com.smartlife.relay.data.tuya

import com.smartlife.relay.domain.TimerKind
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudTimerRepositoryTest {
    private fun cloud(vararg s: CloudSchedule) = object : TuyaCloud {
        override suspend fun pairingToken() = error("unused")
        override suspend fun devices() = emptyList<CloudDevice>()
        override suspend fun setSwitch(deviceId: String, on: Boolean) = on
        override suspend fun dataPoints(deviceId: String) = emptyList<DataPoint>()
        override suspend fun schedules(deviceId: String) = s.toList()
    }

    @Test fun `Tuya counts the week from Sunday, this app from Monday`() {
        assertEquals(0b1001111, CloudTimerRepository.weekdayMask("1111100"))   // Sun to Thu -> Mon Tue Wed Thu Sun
        assertEquals(0b0011111, CloudTimerRepository.weekdayMask("0111110"))   // Mon to Fri
        assertEquals(0b0010000, CloudTimerRepository.weekdayMask("0000010"))   // Friday only (bit 4: Mon is bit 0)
        assertEquals(0, CloudTimerRepository.weekdayMask("0000000"))
        assertEquals(0x7F, CloudTimerRepository.weekdayMask("1111111"))
    }

    @Test fun `the real wolfovich schedule maps to a weekly on and off timer`() {
        val on = CloudTimerRepository.toTimer("d", CloudSchedule("1", "05:50", "1111100", true, true, "00000000"))
        assertEquals(TimerKind.WEEKLY, on.kind); assertEquals(5 * 60 + 50, on.minuteOfDay); assertTrue(on.turnOn); assertTrue(on.enabled)
        val off = CloudTimerRepository.toTimer("d", CloudSchedule("2", "06:11", "1111100", false, false, "00000000"))
        assertFalse(off.turnOn); assertFalse(off.enabled); assertEquals(6 * 60 + 11, off.minuteOfDay)
    }

    @Test fun `every day and one-off schedules are told apart`() {
        assertEquals(TimerKind.DAILY, CloudTimerRepository.toTimer("d", CloudSchedule("1", "07:00", "1111111", true, true, "00000000")).kind)
        assertEquals(TimerKind.ONCE, CloudTimerRepository.toTimer("d", CloudSchedule("1", "07:00", "0000000", true, true, "20261130")).kind)
    }

    @Test fun `the repository lists the cloud's schedules and refuses to change them`() = runBlocking {
        val repo = CloudTimerRepository(cloud(CloudSchedule("1", "05:50", "1111100", true, true, "00000000")))
        assertEquals(listOf("1"), repo.timers("d").first().map { it.id })
        assertTrue(repo.save(repo.timers("d").first().first()).isFailure)
    }
}
