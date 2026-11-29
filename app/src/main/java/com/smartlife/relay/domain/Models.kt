package com.smartlife.relay.domain

data class Session(val email: String)

data class Room(val id: String, val name: String)

data class Home(val id: String, val name: String, val rooms: List<Room>)

data class Device(
    val id: String,
    val name: String,
    val roomId: String?,
    val category: String,
    val online: Boolean,
)

enum class Transport { LAN, CLOUD, NONE }

/** Last confirmed state of a relay. [pending] is true while a command is in flight. */
data class DeviceState(
    val deviceId: String,
    val on: Boolean,
    val online: Boolean,
    val updatedAtMs: Long,
    val pending: Boolean = false,
    val transport: Transport = Transport.NONE,
    val error: String? = null,
)

enum class TimerKind { COUNTDOWN, DAILY, WEEKLY }

data class DeviceTimer(
    val id: String,
    val deviceId: String,
    val kind: TimerKind,
    /** true = switch on when the timer fires, false = switch off. */
    val turnOn: Boolean,
    val seconds: Int = 0,
    val minuteOfDay: Int = 0,
    /** Bit 0 = Monday ... bit 6 = Sunday. */
    val weekdayMask: Int = 0,
    val enabled: Boolean = true,
) {
    /** Returns an error message, or null when the timer is valid. */
    fun validate(): String? = when (kind) {
        TimerKind.COUNTDOWN -> if (seconds !in 1..86_400) "Countdown must be between 1 second and 24 hours" else null
        TimerKind.DAILY -> if (minuteOfDay !in 0..1439) "Time of day is out of range" else null
        TimerKind.WEEKLY -> when {
            minuteOfDay !in 0..1439 -> "Time of day is out of range"
            weekdayMask and 0x7F == 0 -> "Pick at least one weekday"
            else -> null
        }
    }
}

data class PairCandidate(val id: String, val name: String, val via: String)

enum class PairFailure(val message: String) {
    WRONG_WIFI_PASSWORD("The Wi-Fi password was rejected"),
    FIVE_GHZ("This network is 5 GHz; the device needs 2.4 GHz"),
    NOT_IN_PAIRING_MODE("The device is not in pairing mode"),
    TIMEOUT("Pairing timed out"),
    NOT_SUPPORTED("Pairing is not available in this build yet: no Tuya backend is connected"),
}

sealed interface PairingEvent {
    data class Progress(val step: String, val percent: Int) : PairingEvent
    data class Done(val device: Device) : PairingEvent
    data class Failed(val reason: PairFailure) : PairingEvent
}
