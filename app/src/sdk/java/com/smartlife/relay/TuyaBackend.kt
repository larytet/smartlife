package com.smartlife.relay

import android.app.Application
import android.content.Context
import com.smartlife.relay.data.sdk.SdkAuth
import com.smartlife.relay.data.sdk.SdkPairing
import com.smartlife.relay.data.shared.SharedDeviceStore
import com.smartlife.relay.data.tuya.HotspotConnector
import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.WifiScanner
import com.thingclips.smart.home.sdk.ThingHomeSdk

/** The build that uses the closed-source Tuya App SDK. Chosen with `-Ptuya.backend=sdk` (the default). */
object TuyaBackend {
    const val NAME = "sdk"

    fun init(app: Application) {
        // The Tuya App SDK must start on the main thread, in every process.
        ThingHomeSdk.init(app, BuildConfig.TUYA_APP_KEY, BuildConfig.TUYA_APP_SECRET)
        ThingHomeSdk.setDebugMode(BuildConfig.DEBUG || BuildConfig.TUYA_DEBUG)
    }

    fun auth(context: Context): AuthRepository = SdkAuth()

    fun pairing(context: Context, store: SharedDeviceStore, hotspot: HotspotConnector, wifi: WifiScanner): PairingService =
        SdkPairing(store, hotspot, wifi)
}
