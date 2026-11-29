package com.smartlife.relay.data.tuya

import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.Session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single-user personal build: the project keys are the credential, so there is no sign-in. Anything that would create
 * or check an account says it is not available.
 */
class ProjectAuth(label: String = "Tuya project") : AuthRepository {
    override val session: StateFlow<Session?> = MutableStateFlow<Session?>(Session(label)).asStateFlow()
    private fun <T> unavailable(): Result<T> = Result.failure(UnsupportedOperationException("Sign-in is not used in this build"))
    override suspend fun sendCode(email: String) = unavailable<Unit>()
    override suspend fun register(email: String, code: String, password: String) = unavailable<Session>()
    override suspend fun login(email: String, password: String) = unavailable<Session>()
    override suspend fun loginWithGoogle(idToken: String, email: String?) = unavailable<Session>()
    override fun logout() = Unit
}

