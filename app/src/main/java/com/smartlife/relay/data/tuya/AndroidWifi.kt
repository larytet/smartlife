package com.smartlife.relay.data.tuya

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.core.content.ContextCompat
import com.smartlife.relay.domain.PairFailure
import com.smartlife.relay.domain.WifiNetwork
import com.smartlife.relay.domain.WifiScanner
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The runtime permission needed to list Wi-Fi networks and join a setup hotspot on this Android version. */
fun wifiPermission(): String =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION

/** A live connection to a device's setup hotspot; closing it hands the phone back to its normal Wi-Fi. */
interface HotspotConnection : AutoCloseable {
    val link: DeviceLink
}

interface HotspotConnector {
    suspend fun connect(ssid: String, timeoutMs: Long = 60_000): HotspotConnection
}

/**
 * Joins an open setup hotspot with the platform API (WifiNetworkSpecifier, Android 10+). Android shows its own
 * "connect to this device?" prompt, and the connection exists only while this app holds it: sockets are bound to that
 * network, so the rest of the phone keeps its normal connection.
 */
class AndroidHotspotConnector(context: Context) : HotspotConnector {
    private val appContext = context.applicationContext

    override suspend fun connect(ssid: String, timeoutMs: Long): HotspotConnection {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw ProvisionException(PairFailure.HOTSPOT_UNAVAILABLE, "Joining the setup hotspot needs Android 10 or newer")
        }
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)   // the hotspot has no internet
            .setNetworkSpecifier(WifiNetworkSpecifier.Builder().setSsid(ssid).build())
            .build()
        return suspendCancellableCoroutine { cont ->
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (cont.isActive) cont.resume(Connection(appContext, cm, this, network))
                }

                override fun onUnavailable() {
                    if (cont.isActive) cont.resumeWithException(ProvisionException(PairFailure.HOTSPOT_UNAVAILABLE, "The hotspot was not joined"))
                }
            }
            cm.requestNetwork(request, callback, timeoutMs.toInt())
            cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
        }
    }

    private class Connection(
        context: Context,
        private val cm: ConnectivityManager,
        private val callback: ConnectivityManager.NetworkCallback,
        private val network: Network,
    ) : HotspotConnection {
        // Android filters incoming multicast/broadcast to save power unless a lock is held.
        private val lock = context.getSystemService(WifiManager::class.java).createMulticastLock("tuya-ap").apply {
            setReferenceCounted(false)
            acquire()
        }

        override val link = object : DeviceLink {
            override fun openUdp(port: Int): DatagramSocket = DatagramSocket(null).apply {
                reuseAddress = true
                network.bindSocket(this)
                bind(InetSocketAddress(port))
            }

            override fun connectTcp(host: String, port: Int, timeoutMs: Int): Socket =
                network.socketFactory.createSocket().apply { connect(InetSocketAddress(host, port), timeoutMs) }
        }

        override fun close() {
            runCatching { lock.release() }
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }
}

/** Lists nearby networks with the platform scanner. Needs the nearby-Wi-Fi permission (location on Android 12 and below). */
class AndroidWifiScanner(context: Context) : WifiScanner {
    private val appContext = context.applicationContext

    fun requiredPermission(): String = wifiPermission()

    @SuppressLint("MissingPermission")
    override suspend fun currentSsid(): String? {
        if (ContextCompat.checkSelfPermission(appContext, requiredPermission()) != PackageManager.PERMISSION_GRANTED) return null
        val wifi = appContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val ssid = runCatching { wifi.connectionInfo?.ssid }.getOrNull()?.removeSurrounding("\"") ?: return null
        // a setup hotspot is the device being paired, not the home network
        return ssid.takeIf { it.isNotBlank() && it != WifiManager.UNKNOWN_SSID && !isSetupHotspot(it) }
    }

    @SuppressLint("MissingPermission")
    override suspend fun scan(): Result<List<WifiNetwork>> {
        if (ContextCompat.checkSelfPermission(appContext, requiredPermission()) != PackageManager.PERMISSION_GRANTED) {
            return Result.failure(SecurityException("Allow nearby devices / location to list Wi-Fi networks"))
        }
        val wifi = appContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION") runCatching { wifi.startScan() }   // throttled by Android; the cached results are still returned
        delay(2_500)
        return try {
            @Suppress("DEPRECATION")
            val results = wifi.scanResults.mapNotNull { r -> r.SSID?.takeIf { it.isNotBlank() }?.let { WifiNetwork(it, r.frequency, r.level) } }
            // one entry per name AND band, so a dual-band network keeps its 2.4 GHz entry
            Result.success(results.groupBy { it.ssid to it.is24Ghz }.map { (_, same) -> same.maxBy { it.level } }.sortedByDescending { it.level })
        } catch (e: SecurityException) {
            Result.failure(e)
        }
    }
}
