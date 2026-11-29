package com.smartlife.relay.data.google

import android.content.Context
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import kotlinx.coroutines.CancellationException

data class GoogleAccount(val idToken: String, val email: String?, val displayName: String?)

/** Gets a Google ID token for the account the user picks. Needs an Activity [Context] to show the chooser. */
interface GoogleSignIn {
    suspend fun signIn(context: Context): Result<GoogleAccount>
}

/**
 * Credential Manager implementation. [webClientId] is the OAuth client ID of type "Web application" from the
 * Google Cloud project, which must also contain an "Android" OAuth client for this package name and signing
 * certificate SHA-1. Failures are returned with a message fit to show the user.
 */
class CredentialManagerGoogleSignIn(private val webClientId: String) : GoogleSignIn {
    override suspend fun signIn(context: Context): Result<GoogleAccount> {
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(GetSignInWithGoogleOption.Builder(webClientId).build())
            .build()
        return try {
            val credential = CredentialManager.create(context).getCredential(context, request).credential
            if (credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val g = GoogleIdTokenCredential.createFrom(credential.data)
                Result.success(GoogleAccount(g.idToken, g.id, g.displayName))
            } else {
                Result.failure(IllegalStateException("Google returned an unexpected credential"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GetCredentialCancellationException) {
            Result.failure(IllegalStateException("Google sign-in was cancelled"))
        } catch (e: NoCredentialException) {
            Result.failure(IllegalStateException("No Google account is available on this device"))
        } catch (e: GoogleIdTokenParsingException) {
            Result.failure(IllegalStateException("Google sign-in returned an invalid token"))
        } catch (e: GetCredentialException) {
            Result.failure(IllegalStateException("Google sign-in failed: ${e.message ?: e.type}"))
        }
    }
}
