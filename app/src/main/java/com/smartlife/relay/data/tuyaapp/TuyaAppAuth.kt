package com.smartlife.relay.data.tuyaapp

import com.smartlife.relay.data.shared.SharedDeviceStore
import com.smartlife.relay.data.tuya.ApPairingService
import com.smartlife.relay.data.tuya.HotspotConnector
import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.PairCandidate
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.PairingEvent
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.Session
import com.smartlife.relay.domain.SharedDevice
import com.smartlife.relay.domain.WifiScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import java.util.Locale

/** Accounts of this app's own user pool, with no Tuya SDK: the same calls the SDK makes, written in Kotlin. */
class TuyaAppAuth(
    client: TuyaAppClient,
    private val store: TuyaAppRuntime.SessionStore,
    private val cloud: TuyaAppCloudHolder,
    countryCode: String = defaultCountryCode(),
) : AuthRepository {
    private val account = TuyaAppAccount(client, countryCode)
    private val state = MutableStateFlow(store.load()?.also { cloud.session = it }?.let { Session(it.email) })
    override val session: StateFlow<Session?> = state.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var current: TuyaSession? = cloud.session

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> =
        try { Result.success(block()) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }

    private fun signedIn(s: TuyaSession): Session { store.save(s); cloud.session = s; current = s; cloud.forgetHome(); return Session(s.email).also { state.value = it } }

    override suspend fun sendCode(email: String) = attempt { account.sendRegisterCode(email) }
    override suspend fun register(email: String, code: String, password: String) = attempt { signedIn(account.register(email, code, password)) }
    override suspend fun login(email: String, password: String) = attempt { signedIn(account.login(email, password)) }
    override suspend fun sendResetCode(email: String) = attempt { account.sendResetCode(email) }
    override suspend fun resetPassword(email: String, code: String, newPassword: String) = attempt { account.resetPassword(email, code, newPassword) }
    override suspend fun loginWithGoogle(idToken: String, email: String?): Result<Session> =
        Result.failure(UnsupportedOperationException("Google sign-in is not available"))

    override fun logout() {
        val s = current
        current = null; state.value = null; cloud.session = null; cloud.forgetHome(); store.save(null)
        if (s != null) scope.launch { account.logout(s) }
    }

    companion object {
        /** Calling code for the phone's region. Tuya needs one with every sign-up; a few common ones, else 1. */
        fun defaultCountryCode(region: String = Locale.getDefault().country): String = when (region.uppercase()) {
            "IL" -> "972"; "GB" -> "44"; "DE" -> "49"; "FR" -> "33"; "IT" -> "39"; "ES" -> "34"; "NL" -> "31"; "PL" -> "48"
            "RU" -> "7"; "UA" -> "380"; "TR" -> "90"; "IN" -> "91"; "AU" -> "61"; "CA", "US" -> "1"; "SE" -> "46"; "CH" -> "41"
            "AT" -> "43"; "BE" -> "32"; "PT" -> "351"; "GR" -> "30"; "CZ" -> "420"; "RO" -> "40"; "BG" -> "359"; "AE" -> "971"
            else -> "1"
        }
    }
}

/** Shares the signed-in session between [TuyaAppAuth] (which sets it) and [TuyaAppCloud] (which reads it). */
class TuyaAppCloudHolder(client: TuyaAppClient) {
    @Volatile var session: TuyaSession? = null
    val cloud = TuyaAppCloud(client) { session }
    fun forgetHome() = cloud.forgetHome()
}

/** Wi-Fi setup through the device's hotspot, with the pairing token and the device's local key from the app gateway. */
class TuyaAppPairing(
    private val store: SharedDeviceStore,
    hotspot: HotspotConnector,
    scanner: WifiScanner,
    private val cloud: TuyaAppCloud,
) : PairingService {
    private val inner = ApPairingService(cloud, hotspot, scanner)

    override fun candidates(): Flow<PairCandidate> = inner.candidates()

    override fun pair(candidate: PairCandidate, ssid: String, password: String): Flow<PairingEvent> = flow {
        inner.pair(candidate, ssid, password).collect { event ->
            if (event is PairingEvent.Done) {
                val key = runCatching { cloud.devices().firstOrNull { it.id == event.device.id }?.localKey }.getOrNull()
                if (key.isNullOrBlank()) { emit(PairingEvent.Failed(PairFailure.CLOUD_ERROR)); return@collect }
                store.put(SharedDevice(event.device.id, key, event.device.name))
            }
            emit(event)
        }
    }
}
