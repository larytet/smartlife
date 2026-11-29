package com.smartlife.relay

import android.app.Application
import com.smartlife.relay.data.google.CredentialManagerGoogleSignIn

class SmartLifeApp : Application() {
    /** Replaceable so instrumented tests can start from a known backend. Created in [onCreate], once a Context exists. */
    lateinit var container: AppContainer

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.TUYA_APP_KEY.isNotBlank()) {
            TuyaBackend.init(this)
        }
        container = createContainer().apply {
            // Set `google.webClientId` in local.properties to enable "Continue with Google".
            if (BuildConfig.GOOGLE_WEB_CLIENT_ID.isNotBlank()) googleSignIn = CredentialManagerGoogleSignIn(BuildConfig.GOOGLE_WEB_CLIENT_ID)
        }
    }

    /** The one build: no keys or devices inside; everything is entered or imported at run time. */
    private fun createContainer(): AppContainer = SharedContainer.create(this)
}
