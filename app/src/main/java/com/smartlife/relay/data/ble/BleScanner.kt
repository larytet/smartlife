package com.smartlife.relay.data.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.smartlife.relay.domain.PairCandidate
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/** Platform Bluetooth LE scan that turns advertisements into pairing candidates. */
open class BleScanner(private val context: Context) {

    /**
     * Runtime permissions to request. Android 12+ needs BLUETOOTH_SCAN to scan and BLUETOOTH_CONNECT to read device
     * names and, later, to connect for Wi-Fi setup; older versions need location for scanning.
     */
    open fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** True when scanning is allowed. Denying only BLUETOOTH_CONNECT still permits a scan, just without names. */
    open fun hasPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) granted(Manifest.permission.BLUETOOTH_SCAN)
        else granted(Manifest.permission.ACCESS_FINE_LOCATION)

    /** True when device names can be read and connections opened. */
    open fun canConnect(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(Manifest.permission.BLUETOOTH_CONNECT)

    open fun isAvailable(): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
            context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    /** Emits each distinct advertiser once. Fails with [IllegalStateException] when Bluetooth is unavailable. */
    @SuppressLint("MissingPermission")
    open fun scan(): Flow<PairCandidate> = callbackFlow {
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner
        if (scanner == null || !hasPermission()) {
            close(IllegalStateException("Bluetooth scan is not available"))
            return@callbackFlow
        }
        val seen = HashSet<String>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val address = result.device.address
                if (seen.add(address)) {
                    // The advertisement often has no name; the system's cached name needs BLUETOOTH_CONNECT.
                    val name = result.scanRecord?.deviceName
                        ?: (if (canConnect()) result.device.name else null)
                        ?: "Unnamed device ($address)"
                    trySend(PairCandidate(address, name, "Bluetooth · ${result.rssi} dBm"))
                }
            }

            override fun onScanFailed(errorCode: Int) {
                close(IllegalStateException("Bluetooth scan failed (code $errorCode)"))
            }
        }
        scanner.startScan(callback)
        awaitClose { scanner.stopScan(callback) }
    }
}
