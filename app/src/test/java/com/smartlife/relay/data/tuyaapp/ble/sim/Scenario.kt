package com.smartlife.relay.data.tuyaapp.ble.sim

import com.smartlife.relay.domain.PairFailure
import java.util.Random

/** How one leg of the pairing reaches the cloud. */
enum class Reach {
    UP,
    /** No network: every call fails as unreachable. */
    DOWN,
    /** The first call of each kind fails as unreachable; trying again works. */
    FLAKY,
    /** The server answers every call with an error (for example an expired session). Repeating does not help. */
    REJECTED,
}

/** How the module itself reaches the cloud once it is on Wi-Fi. Independent of the phone's own connection. */
enum class DeviceCloud {
    UP,
    /** The module joins Wi-Fi but cannot reach the cloud, so it never registers. */
    DOWN,
    /** It registers late, but inside the wait. */
    SLOW,
}

enum class Fault {
    NONE,
    NOT_ADVERTISING, CONNECT_FAILS, CONNECT_HANGS,
    SILENT_AT_INFO, SILENT_AT_PAIR, DROP_AT_INFO, DROP_AT_PAIR, DROP_MID_MESSAGE,
    PAIR_REFUSED, PAIR_BAD_CRC, PAIR_WRONG_CMD, INFO_TRUNCATED, INFO_GARBAGE, DUP_CHUNK, WRONG_KEY,
    /** Benign: the module behaves in a way the app must tolerate. */
    DROP_AFTER_WIFI, NO_NET_STATUS, NOISE_AFTER_WIFI, SLOW_REPLIES,
}

/** One simulated pairing. Everything the run does follows from these fields, so a failing [id] can be replayed. */
data class Scenario(
    val id: String,
    val pre: Reach = Reach.UP,
    val device: DeviceCloud = DeviceCloud.UP,
    val poll: Reach = Reach.UP,
    val fault: Fault = Fault.NONE,
    val chunk: Int = 243,
    val ssid: String = "HomeNet",
    val password: String = "pass word",
    /** The password the router really has; differs from [password] for a typo. */
    val routerPassword: String = password,
    val fiveGhz: Boolean = false,
    /** The user cancels this long after tapping Pair. */
    val cancelAfterMs: Long? = null,
) {
    override fun toString() = "$id[pre=$pre device=$device poll=$poll fault=$fault chunk=$chunk ssid=${ssid.length}ch pwd=${password.length}ch" +
        (if (routerPassword != password) " wrongPwd" else "") + (if (fiveGhz) " 5GHz" else "") + (cancelAfterMs?.let { " cancel@$it" } ?: "") + "]"

    /** True when the module ends up on the router. */
    val joins get() = password == routerPassword && !fiveGhz
}

sealed interface Outcome {
    data class Paired(val deviceId: String) : Outcome
    data class Failed(val reason: PairFailure) : Outcome
    /** A CloudException: the cloud could not be asked, or refused. */
    data object CloudError : Outcome
    data object Cancelled : Outcome
    data class Crashed(val error: Throwable) : Outcome
    data object Hung : Outcome
}

/** What a correct app does for [s]. A set because a few faults leave more than one acceptable answer. */
fun expected(s: Scenario): Set<Outcome> {
    val ok = Outcome.Paired("dev1")
    val ble = Outcome.Failed(PairFailure.BLUETOOTH_ERROR)
    val result: Set<Outcome> = when {
        s.fault == Fault.NOT_ADVERTISING -> setOf(Outcome.Failed(PairFailure.NOT_IN_PAIRING_MODE))
        // Both legs failed: whichever is noticed first is reported.
        (s.pre == Reach.DOWN || s.pre == Reach.REJECTED) && (s.fault == Fault.CONNECT_FAILS || s.fault == Fault.CONNECT_HANGS) -> setOf(Outcome.CloudError, ble)
        s.pre == Reach.DOWN || s.pre == Reach.REJECTED -> setOf(Outcome.CloudError)
        s.fault in setOf(Fault.CONNECT_FAILS, Fault.CONNECT_HANGS, Fault.SILENT_AT_INFO, Fault.SILENT_AT_PAIR, Fault.DROP_AT_INFO, Fault.DROP_AT_PAIR,
            Fault.DROP_MID_MESSAGE, Fault.PAIR_REFUSED, Fault.PAIR_BAD_CRC, Fault.PAIR_WRONG_CMD, Fault.INFO_TRUNCATED, Fault.INFO_GARBAGE,
            Fault.DUP_CHUNK, Fault.WRONG_KEY) -> setOf(ble)
        // The Wi-Fi details went out. What the app learns now comes only from the cloud.
        s.poll == Reach.REJECTED -> setOf(Outcome.CloudError)
        !s.joins || s.device == DeviceCloud.DOWN ->
            if (s.poll == Reach.DOWN) setOf(Outcome.CloudError) else setOf(Outcome.Failed(PairFailure.TIMEOUT))
        s.poll == Reach.DOWN -> setOf(Outcome.CloudError)      // registered, but the phone cannot confirm it
        else -> setOf(ok)
    }
    return if (s.cancelAfterMs != null) result + Outcome.Cancelled else result
}

object Scenarios {
    private val benign = listOf(Fault.NONE, Fault.DROP_AFTER_WIFI, Fault.NO_NET_STATUS, Fault.NOISE_AFTER_WIFI, Fault.SLOW_REPLIES)

    /** The cloud states crossed with the module behaviours that matter for them. */
    fun matrix(): List<Scenario> {
        val out = ArrayList<Scenario>()
        // Every combination of the three cloud legs, with a module that behaves and one that drops the link after the Wi-Fi details.
        for (pre in Reach.values()) for (dev in DeviceCloud.values()) for (poll in Reach.values()) for (f in listOf(Fault.NONE, Fault.DROP_AFTER_WIFI))
            out += Scenario("cloud-$pre-$dev-$poll-$f", pre, dev, poll, f)
        // Every module fault against each state of the phone's cloud before Bluetooth (the later legs do not matter once the module failed).
        for (f in Fault.values()) if (f != Fault.NONE) for (pre in Reach.values())
            out += Scenario("fault-$f-$pre", pre, fault = f, chunk = if (f == Fault.DROP_MID_MESSAGE || f == Fault.DUP_CHUNK) 20 else 243)
        // Benign module behaviours with a flaky poll.
        for (f in benign) out += Scenario("benign-$f", poll = Reach.FLAKY, fault = f)
        // Chunk sizes: the minimum ATT payload, odd sizes and the largest the module accepts.
        for (c in listOf(20, 21, 23, 64, 100, 185, 243)) out += Scenario("chunk-$c", chunk = c)
        // Wi-Fi details that must survive the JSON and the BLE framing unchanged.
        val ssids = listOf("a", "Café ☕", "say \"hi\"", "back\\slash", "📶 Wi-Fi", "x".repeat(32), "multi word  ssid", "ssid{with}[json]")
        val pwds = listOf("", "p", "p\"w'\\", "ключ-пароль", "x".repeat(63), "emoji🔑", "tab\tand\nnewline", "{\"a\":1}")
        for ((i, ssid) in ssids.withIndex()) out += Scenario("ssid-$i", ssid = ssid, chunk = 20 + 30 * i)
        for ((i, pwd) in pwds.withIndex()) out += Scenario("pwd-$i", password = pwd, chunk = 20 + 30 * i)
        // Wi-Fi the module cannot join.
        out += Scenario("wrong-password", password = "typo", routerPassword = "pass word")
        out += Scenario("five-ghz", fiveGhz = true)
        // The user gives up part-way, at times that fall in each stage.
        for (t in listOf(0L, 5L, 15L, 40L, 80L, 150L, 300L)) out += Scenario("cancel-$t", device = DeviceCloud.SLOW, cancelAfterMs = t)
        return out
    }

    /** Random combinations. The same [seed] always gives the same scenario. */
    fun random(seed: Long): Scenario {
        val r = Random(seed)
        fun <T> pick(xs: List<T>) = xs[r.nextInt(xs.size)]
        val ssids = listOf("HomeNet", "Café ☕", "say \"hi\"", "x".repeat(32), "📶", "a b")
        val pwds = listOf("pass word", "", "p\"w'\\", "ключ", "x".repeat(63))
        val password = pick(pwds)
        val fault = if (r.nextInt(100) < 45) Fault.NONE else pick(Fault.values().toList())
        return Scenario(
            id = "seed-$seed",
            pre = if (r.nextInt(100) < 60) Reach.UP else pick(Reach.values().toList()),
            device = pick(DeviceCloud.values().toList()),
            poll = if (r.nextInt(100) < 60) Reach.UP else pick(Reach.values().toList()),
            fault = fault,
            chunk = pick(listOf(20, 21, 23, 64, 100, 185, 243)).let { if (fault == Fault.DROP_MID_MESSAGE || fault == Fault.DUP_CHUNK) 20 else it },
            ssid = pick(ssids), password = password,
            routerPassword = if (r.nextInt(100) < 10) password + "!" else password,
            fiveGhz = r.nextInt(100) < 5,
            cancelAfterMs = if (r.nextInt(100) < 15) r.nextInt(400).toLong() else null,
        )
    }
}
