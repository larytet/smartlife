package com.smartlife.relay

import android.app.Application
import com.smartlife.relay.data.google.CredentialManagerGoogleSignIn

class SmartLifeApp : Application() {
    val container = AppContainer().apply {
        // Set `google.webClientId` in local.properties to enable "Continue with Google".
        if (BuildConfig.GOOGLE_WEB_CLIENT_ID.isNotBlank()) googleSignIn = CredentialManagerGoogleSignIn(BuildConfig.GOOGLE_WEB_CLIENT_ID)
    }
}
