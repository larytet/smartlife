package com.smartlife.relay.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.autofill.AutofillType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.smartlife.relay.AppContainer
import com.smartlife.relay.data.google.GoogleAccount
import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.ui.autofill
import com.smartlife.relay.ui.vmFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AuthViewModel(private val auth: AuthRepository) : ViewModel() {
    data class Ui(val signUp: Boolean = false, val reset: Boolean = false, val busy: Boolean = false, val error: String? = null, val info: String? = null)

    private val _ui = MutableStateFlow(Ui())
    val ui = _ui.asStateFlow()

    fun toggleMode() = _ui.update { Ui(signUp = !it.signUp) }

    fun showReset(on: Boolean) = _ui.update { Ui(reset = on) }

    fun sendResetCode(email: String) = viewModelScope.launch {
        _ui.update { it.copy(busy = true, error = null, info = null) }
        auth.sendResetCode(email).fold(
            onSuccess = { _ui.update { s -> s.copy(busy = false, info = "Verification code sent") } },
            onFailure = { e -> _ui.update { s -> s.copy(busy = false, error = e.message) } },
        )
    }

    fun resetPassword(email: String, code: String, newPassword: String) = viewModelScope.launch {
        _ui.update { it.copy(busy = true, error = null, info = null) }
        auth.resetPassword(email, code, newPassword).fold(
            onSuccess = { _ui.value = Ui(info = "Password changed. Sign in with the new password.") },
            onFailure = { e -> _ui.update { s -> s.copy(busy = false, error = e.message) } },
        )
    }

    fun sendCode(email: String) = viewModelScope.launch {
        _ui.update { it.copy(busy = true, error = null, info = null) }
        auth.sendCode(email).fold(
            onSuccess = { _ui.update { s -> s.copy(busy = false, info = "Verification code sent") } },
            onFailure = { e -> _ui.update { s -> s.copy(busy = false, error = e.message) } },
        )
    }

    fun googleSignedIn(account: GoogleAccount) = viewModelScope.launch {
        _ui.update { it.copy(busy = true, error = null, info = null) }
        auth.loginWithGoogle(account.idToken, account.email)
            .onFailure { e -> _ui.update { s -> s.copy(busy = false, error = e.message) } }
            .onSuccess { _ui.update { s -> s.copy(busy = false) } }
    }

    fun googleFailed(message: String?) = _ui.update { it.copy(busy = false, error = message ?: "Google sign-in failed") }

    fun submit(email: String, password: String, code: String) = viewModelScope.launch {
        _ui.update { it.copy(busy = true, error = null, info = null) }
        val signUp = _ui.value.signUp
        val r = if (signUp) auth.register(email, code, password) else auth.login(email, password)
        r.onFailure { e -> _ui.update { s -> s.copy(busy = false, error = e.message) } }
            .onSuccess { _ui.update { s -> s.copy(busy = false) } }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SignInScreen(c: AppContainer) {
    val vm: AuthViewModel = viewModel(factory = vmFactory { AuthViewModel(c.auth) })
    val ui by vm.ui.collectAsState()
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    val google = c.googleSignIn
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            Text(if (ui.reset) "Reset password" else if (ui.signUp) "Create account" else "Sign in", style = MaterialTheme.typography.headlineMedium)
            OutlinedTextField(
                email, { email = it }, label = { Text("E-mail") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth().testTag("email")
                    .autofill(listOf(AutofillType.EmailAddress, AutofillType.Username)) { email = it },
            )
            if (ui.signUp || ui.reset) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        code, { code = it }, label = { Text("Verification code") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f).testTag("code"),
                    )
                    OutlinedButton({ if (ui.reset) vm.sendResetCode(email.trim()) else vm.sendCode(email.trim()) }, enabled = !ui.busy, modifier = Modifier.testTag("sendCode")) { Text("Send code") }
                }
            }
            OutlinedTextField(
                password, { password = it }, label = { Text(if (ui.reset) "New password" else "Password") }, singleLine = true,
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton({ showPassword = !showPassword }, modifier = Modifier.testTag("toggle-password")) {
                        Text(if (showPassword) "Hide" else "Show")
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth().testTag("password")
                    .autofill(listOf(if (ui.signUp || ui.reset) AutofillType.NewPassword else AutofillType.Password)) { password = it },
            )
            ui.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("error")) }
            ui.info?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("info")) }
            Button(
                { if (ui.reset) vm.resetPassword(email.trim(), code.trim(), password) else vm.submit(email.trim(), password, code.trim()) },
                enabled = !ui.busy && email.isNotBlank() && password.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().testTag("submit"),
            ) { Text(if (ui.reset) "Change password" else if (ui.signUp) "Sign up" else "Sign in") }
            if (ui.reset) {
                TextButton({ vm.showReset(false) }, modifier = Modifier.testTag("backToSignIn")) { Text("Back to sign in") }
            } else {
                TextButton({ vm.toggleMode() }, modifier = Modifier.testTag("toggleMode")) {
                    Text(if (ui.signUp) "I already have an account" else "Create an account")
                }
                TextButton({ vm.showReset(true) }, modifier = Modifier.testTag("forgotPassword")) { Text("Forgot password?") }
            }
            if (google != null && !ui.reset) {
                OutlinedButton(
                    {
                        scope.launch {
                            google.signIn(context).fold(
                                onSuccess = { vm.googleSignedIn(it) },
                                onFailure = { vm.googleFailed(it.message) },
                            )
                        }
                    },
                    enabled = !ui.busy,
                    modifier = Modifier.fillMaxWidth().testTag("google"),
                ) { Text("Continue with Google") }
            }
        }
    }
}
