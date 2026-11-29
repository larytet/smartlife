package com.smartlife.relay.data.sdk

import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.Session
import com.thingclips.smart.android.user.api.ILoginCallback
import com.thingclips.smart.android.user.api.ILogoutCallback
import com.thingclips.smart.android.user.api.IRegisterCallback
import com.thingclips.smart.android.user.api.IResetPasswordCallback
import com.thingclips.smart.android.user.api.IValidateCallback
import com.thingclips.smart.android.user.bean.User
import com.thingclips.smart.home.sdk.ThingHomeSdk
import com.thingclips.smart.sdk.api.IResultCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Accounts of this app's own user pool, created and signed in with the Tuya App SDK. These are not Smart Life
 * accounts, and each one sees only its own devices.
 */
class SdkAuth(private val countryCode: String = defaultCountryCode()) : AuthRepository {
    private val state = MutableStateFlow(current())
    override val session: StateFlow<Session?> = state.asStateFlow()

    private fun current(): Session? = runCatching {
        val user = ThingHomeSdk.getUserInstance()
        if (user.isLogin) Session(user.user?.email?.takeIf { it.isNotBlank() } ?: user.user?.username.orEmpty()) else null
    }.getOrNull()

    override suspend fun sendCode(email: String): Result<Unit> = suspendCancellableCoroutine { c ->
        ThingHomeSdk.getUserInstance().getRegisterEmailValidateCode(countryCode, email, object : IResultCallback {
            override fun onSuccess() = c.resume(Result.success(Unit))
            override fun onError(code: String?, error: String?) = c.resume(Result.failure(SdkException(code, error)))
        })
    }

    override suspend fun register(email: String, code: String, password: String): Result<Session> = suspendCancellableCoroutine { c ->
        ThingHomeSdk.getUserInstance().registerAccountWithEmail(countryCode, email, password, code, object : IRegisterCallback {
            override fun onSuccess(user: User?) { state.value = Session(email); c.resume(Result.success(Session(email))) }
            override fun onError(code: String?, error: String?) = c.resume(Result.failure(SdkException(code, error)))
        })
    }

    override suspend fun login(email: String, password: String): Result<Session> = suspendCancellableCoroutine { c ->
        ThingHomeSdk.getUserInstance().loginWithEmail(countryCode, email, password, object : ILoginCallback {
            override fun onSuccess(user: User?) { state.value = Session(email); c.resume(Result.success(Session(email))) }
            override fun onError(code: String?, error: String?) = c.resume(Result.failure(SdkException(code, error)))
        })
    }

    override suspend fun sendResetCode(email: String): Result<Unit> = suspendCancellableCoroutine { c ->
        ThingHomeSdk.getUserInstance().getEmailValidateCode(countryCode, email, object : IValidateCallback {
            override fun onSuccess() = c.resume(Result.success(Unit))
            override fun onError(code: String?, error: String?) = c.resume(Result.failure(SdkException(code, error)))
        })
    }

    override suspend fun resetPassword(email: String, code: String, newPassword: String): Result<Unit> = suspendCancellableCoroutine { c ->
        ThingHomeSdk.getUserInstance().resetEmailPassword(countryCode, email, code, newPassword, object : IResetPasswordCallback {
            override fun onSuccess() = c.resume(Result.success(Unit))
            override fun onError(code: String?, error: String?) = c.resume(Result.failure(SdkException(code, error)))
        })
    }

    override suspend fun loginWithGoogle(idToken: String, email: String?): Result<Session> =
        Result.failure(UnsupportedOperationException("Google sign-in is not available"))

    override fun logout() {
        ThingHomeSdk.getUserInstance().logout(object : ILogoutCallback {
            override fun onSuccess() { state.value = null }
            override fun onError(code: String?, error: String?) { state.value = null }
        })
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

/** A failure reported by the SDK, with Tuya's error code in the message for support lookups. */
class SdkException(val code: String?, message: String?) : Exception(
    listOfNotNull(message?.takeIf { it.isNotBlank() }, code?.takeIf { it.isNotBlank() }?.let { "(code $it)" }).joinToString(" ").ifBlank { "Sign-in failed" },
)
