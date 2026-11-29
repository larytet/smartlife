package com.smartlife.relay

import android.app.Application
import com.smartlife.relay.data.google.CredentialManagerGoogleSignIn
import com.smartlife.relay.data.tuya.CloudConfig

class SmartLifeApp : Application() {
    /** Replaceable so instrumented tests can start from a known backend. Created in [onCreate], once a Context exists. */
    lateinit var container: AppContainer

    override fun onCreate() {
        super.onCreate()
        container = createContainer().apply {
            // Set `google.webClientId` in local.properties to enable "Continue with Google".
            if (BuildConfig.GOOGLE_WEB_CLIENT_ID.isNotBlank()) googleSignIn = CredentialManagerGoogleSignIn(BuildConfig.GOOGLE_WEB_CLIENT_ID)
        }
    }

    /** The "real" flavor (cloud keys compiled in from tuya.toml) talks to Tuya; every other build holds no keys and gets devices from share codes. */
    private fun createContainer(): AppContainer {
        val config = CloudConfig(BuildConfig.TUYA_CLOUD_ACCESS_ID, BuildConfig.TUYA_CLOUD_ACCESS_SECRET, BuildConfig.TUYA_CLOUD_REGION)
        return if (config.isConfigured) RealContainer.create(this, config) else SharedContainer.create(this)
    }
}
