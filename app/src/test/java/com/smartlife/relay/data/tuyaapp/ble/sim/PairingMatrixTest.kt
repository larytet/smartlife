package com.smartlife.relay.data.tuyaapp.ble.sim

import com.smartlife.relay.data.tuya.CloudException
import com.smartlife.relay.data.tuyaapp.ble.BlePairException
import com.smartlife.relay.data.tuyaapp.ble.TuyaBlePairer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Runs the real [TuyaBlePairer] against a simulated module and cloud, once per scenario in [Scenarios.matrix] and then for random ones.
 * See docs/pairing-tests.md. Set PAIR_SOAK=<n> to run n random scenarios instead of 100.
 */
class PairingMatrixTest {
    private val waitMs = 300L

    private class Result(val s: Scenario, val outcome: Outcome, val problems: List<String>, val ms: Long)

    private fun run(s: Scenario): Result = runBlocking {
        val w = World(s, waitMs)
        val cloud = SimCloud(w)
        val pairer = TuyaBlePairer(
            cloud,
            connect = { _ ->
                when (s.fault) {
                    Fault.CONNECT_FAILS -> { delay(5); throw IOException("GATT error 133") }
                    Fault.CONNECT_HANGS -> awaitCancellation()
                    else -> { delay(5); SimModule(w).also { w.module = it } }
                }
            },
            country = { "IL" },
            stepTimeoutMs = 150, joinWaitMs = 200, registerWaitMs = waitMs, connectTimeoutMs = 300,
            cloudAttempts = 3, cloudRetryMs = 5,
            advertising = { s.fault != Fault.NOT_ADVERTISING },
        )
        var outcome: Outcome = Outcome.Hung
        val started = System.currentTimeMillis()
        val job = launch {
            outcome = try { Outcome.Paired(pairer.pair(MODULE.copy(uuid = w.uuid), s.ssid, s.password) { _, _ -> }.id) }
            catch (e: CancellationException) { outcome = Outcome.Cancelled; throw e }
            catch (e: BlePairException) { Outcome.Failed(e.reason) }
            catch (e: CloudException) { Outcome.CloudError }
            catch (e: Throwable) { Outcome.Crashed(e) }
        }
        s.cancelAfterMs?.let { t -> launch { delay(t); job.cancel() } }
        if (withTimeoutOrNull(4_000) { job.join() } == null) { job.cancelAndJoin(); outcome = Outcome.Hung }
        val ms = System.currentTimeMillis() - started

        val problems = ArrayList<String>()
        val allowed = expected(s)
        val got = outcome
        if (got !in allowed) problems += "got $got, expected one of $allowed"
        if (got is Outcome.Crashed) problems += "uncaught ${got.error}"
        w.module?.let { if (!it.closed) problems += "the link was left open" }
        val calls = w.cloudCalls.get()
        delay(60)
        if (w.cloudCalls.get() != calls) problems += "the cloud was still being called after the pairing ended"
        if (s.fault == Fault.NOT_ADVERTISING && calls != 0) problems += "cloud calls were made for a module that is not advertising"
        if (got is Outcome.Paired) {
            val j = w.module?.wifiJson
            if (j == null) problems += "paired but the module never got Wi-Fi details"
            else {
                if (j["ssid"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content } != s.ssid) problems += "the SSID changed on the way"
                if (j["pwd"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content } != s.password) problems += "the password changed on the way"
            }
        }
        Result(s, got, problems, ms)
    }

    private fun check(name: String, scenarios: List<Scenario>) {
        val results = scenarios.map(::run)
        val byOutcome = results.groupingBy { it.outcome::class.simpleName + ((it.outcome as? Outcome.Failed)?.let { f -> ":" + f.reason } ?: "") }.eachCount().toSortedMap()
        println("$name: ${results.size} pairings, ${results.sumOf { it.ms } / 1000.0}s, outcomes $byOutcome")
        val bad = results.filter { it.problems.isNotEmpty() }
        assertTrue("${bad.size} of ${results.size} pairings misbehaved:\n" + bad.joinToString("\n") { "  ${it.s}\n    " + it.problems.joinToString("\n    ") }, bad.isEmpty())
    }

    @Test fun every_combination_of_cloud_reachability_and_module_behaviour() = check("matrix", Scenarios.matrix())

    @Test fun random_scenarios() {
        val n = System.getenv("PAIR_SOAK")?.toIntOrNull() ?: 100
        check("random", (1..n).map { Scenarios.random(it.toLong()) })
    }

    @Test fun a_scenario_gives_the_same_outcome_every_time() {
        val s = Scenarios.random(7)
        assertTrue(run(s).outcome::class == run(s).outcome::class)
    }

    private companion object {
        val MODULE = com.smartlife.relay.data.tuyaapp.ble.BleModule("00:11:22:33:44:55", "TUYA_", "0123456789abcdef", "key7mapd9sdpyyf9")
    }
}
