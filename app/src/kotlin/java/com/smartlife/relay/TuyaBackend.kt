package com.smartlife.relay

import android.app.Application
import android.content.Context
import com.smartlife.relay.data.shared.SharedDeviceStore
import com.smartlife.relay.data.tuya.HotspotConnector
import com.smartlife.relay.data.tuyaapp.TuyaAppAuth
import com.smartlife.relay.data.tuyaapp.TuyaAppCloudHolder
import com.smartlife.relay.data.tuyaapp.TuyaAppPairing
import com.smartlife.relay.data.tuyaapp.TuyaAppRuntime
import com.smartlife.relay.domain.AuthRepository
import com.smartlife.relay.domain.PairingService
import com.smartlife.relay.domain.WifiScanner

/** The build with no Tuya SDK binaries: Kotlin code speaks the app gateway directly. Chosen with `-Ptuya.backend=kotlin`. */
object TuyaBackend {
    const val NAME = "kotlin"
    private var holder: TuyaAppCloudHolder? = null

    fun init(app: Application) = Unit

    private fun holder(context: Context): TuyaAppCloudHolder =
        holder ?: TuyaAppCloudHolder(TuyaAppRuntime.client(context.applicationContext)).also { holder = it }

    fun auth(context: Context): AuthRepository =
        TuyaAppAuth(TuyaAppRuntime.client(context.applicationContext), TuyaAppRuntime.SessionStore(context.applicationContext), holder(context))

    fun pairing(context: Context, store: SharedDeviceStore, hotspot: HotspotConnector, wifi: WifiScanner): PairingService =
        TuyaAppPairing(store, hotspot, wifi, holder(context).cloud, com.smartlife.relay.data.tuyaapp.ble.TuyaBleRadio(context.applicationContext))
}
