package com.smartlife.relay.data.tuyaapp

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.smartlife.relay.BuildConfig
import com.smartlife.relay.data.shared.SecretBox
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.TimeZone

/** Builds the [TuyaAppClient] for this install: the app's keys from the build, the signing certificate from the package manager. */
object TuyaAppRuntime {
    fun client(context: Context): TuyaAppClient {
        val prefs = context.getSharedPreferences("tuya_app", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("device_id", null) ?: ByteArray(22).also(SecureRandom()::nextBytes).hex().also { prefs.edit().putString("device_id", it).apply() }
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
        val locale = Locale.getDefault()
        val info = TuyaClientInfo(
            appVersion = version, osVersion = Build.VERSION.RELEASE, model = Build.MODEL, brand = Build.BRAND.lowercase(), sdkInt = Build.VERSION.SDK_INT.toString(),
            language = if (locale.country.isEmpty()) locale.language else "${locale.language}_${locale.country}", timeZoneId = TimeZone.getDefault().id, deviceId = deviceId,
        )
        val identity = TuyaAppIdentity(BuildConfig.TUYA_APP_KEY, BuildConfig.TUYA_APP_SECRET, BuildConfig.TUYA_BITMAP_KEY, context.packageName, certificate(context))
        return TuyaAppClient(identity, info)
    }

    @Suppress("DEPRECATION")
    private fun certificate(context: Context): String {
        val pm = context.packageManager
        val bytes = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()?.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes ?: ByteArray(0))
        return digest.joinToString(":") { "%02X".format(it) }
    }

    /** The session, encrypted under a Keystore key, so it survives restarts without sitting in the clear. */
    class SessionStore(context: Context) {
        private val prefs = context.getSharedPreferences("tuya_app", Context.MODE_PRIVATE)
        private val box = SecretBox("tuya_app_session")

        fun load(): TuyaSession? = runCatching {
            val p = prefs.getString("session", null) ?: return null
            val f = String(box.decrypt(p)).split('\n')
            TuyaSession(f[0], f[1].ifEmpty { null }, f[2].ifEmpty { null }, f[3], f[4])
        }.getOrNull()

        fun save(s: TuyaSession?) {
            if (s == null) prefs.edit().remove("session").apply()
            else prefs.edit().putString("session", box.encrypt(listOf(s.sid, s.ecode.orEmpty(), s.uid.orEmpty(), s.email, s.endpoint).joinToString("\n").toByteArray())).apply()
        }
    }
}
