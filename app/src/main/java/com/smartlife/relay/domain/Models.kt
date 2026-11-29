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

enum class TimerKind { COUNTDOWN, DAILY, WEEKLY, ONCE }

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
        TimerKind.DAILY, TimerKind.ONCE -> if (minuteOfDay !in 0..1439) "Time of day is out of range" else null
        TimerKind.WEEKLY -> when {
            minuteOfDay !in 0..1439 -> "Time of day is out of range"
            weekdayMask and 0x7F == 0 -> "Pick at least one weekday"
            else -> null
        }
    }
}

/** [canPair] is false for devices that are only listed, such as Bluetooth finds of the platform scanner. */
data class PairCandidate(val id: String, val name: String, val via: String, val canPair: Boolean = !via.startsWith("Bluetooth"))

/** A Wi-Fi network seen by the phone. Tuya devices only join 2.4 GHz networks. */
data class WifiNetwork(val ssid: String, val frequencyMhz: Int, val level: Int) {
    val is24Ghz: Boolean get() = frequencyMhz in 2400..2500
}

enum class PairFailure(val message: String) {
    WRONG_WIFI_PASSWORD("The Wi-Fi password was rejected"),
    FIVE_GHZ("This network is 5 GHz; the device needs 2.4 GHz"),
    NOT_IN_PAIRING_MODE("The device is not in pairing mode"),
    TIMEOUT("Pairing timed out"),
    NOT_SUPPORTED("Pairing is not available in this build yet: no Tuya backend is connected"),
    NEEDS_KEYS("No Tuya project keys are set. Enter them in Settings to add new devices"),
    NOT_A_SETUP_HOTSPOT("Only a device in Wi-Fi setup mode can be paired: hold its button until the light blinks slowly, then pick the SmartLife-XXXX entry"),
    CLOUD_ERROR("Could not reach the Tuya cloud. Check the internet connection and the project keys"),
    HOTSPOT_UNAVAILABLE("Could not join the device's setup hotspot. Approve the Android prompt and keep the device blinking slowly"),
    UNSUPPORTED_FIRMWARE("This device uses a setup scheme the app does not support yet"),
    SETUP_REJECTED("The device did not accept the Wi-Fi details"),
    BLUETOOTH_ERROR("Setting the device up over Bluetooth failed. Keep the phone close, the device in pairing mode, and check the Wi-Fi password"),
    REGISTRATION_TIMEOUT("The device accepted the setup but did not register. Check the Wi-Fi password and that the network is 2.4 GHz"),
}

sealed interface PairingEvent {
    data class Progress(val step: String, val percent: Int) : PairingEvent
    data class Done(val device: Device) : PairingEvent
    data class Failed(val reason: PairFailure) : PairingEvent
}

/** One line of a device's reported status, already formatted for display. */
data class ReportItem(val code: String, val label: String, val value: String)

/** The status a device last reported (through the cloud), formatted for display. */
data class DeviceReport(val items: List<ReportItem>, val fetchedAtMs: Long)
