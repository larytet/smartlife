package com.smartlife.relay.data.tuyaapp.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Finds Tuya modules by what they advertise and opens GATT connections to them. Needs the Bluetooth permissions the UI asks for. */
@SuppressLint("MissingPermission")
class TuyaBleRadio(private val context: Context) {
    private val adapter: BluetoothAdapter? get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    /** Each module once, with its uuid decrypted. Modules whose advertisement does not parse are skipped. */
    fun modules(): Flow<BleModule> = callbackFlow {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) { close(IllegalStateException("Bluetooth is not available")); return@callbackFlow }
        val seen = HashSet<String>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord ?: return
                val service = record.getServiceData(ParcelUuid(UUID.fromString(TuyaBle.SERVICE_UUID))) ?: return
                val manufacturer = record.getManufacturerSpecificData(TuyaBle.COMPANY_ID) ?: return
                if (service.size < 20 || manufacturer.size < 20 || !seen.add(result.device.address)) return
                val uuid = runCatching { TuyaBle.uuidFromAdvertisement(service, manufacturer) }.getOrNull() ?: return
                val name = record.deviceName?.takeIf { it.isNotBlank() } ?: "Tuya device ${uuid.takeLast(4)}"
                trySend(BleModule(result.device.address, name, uuid, String(service.copyOfRange(4, service.size), Charsets.US_ASCII)))
            }

            override fun onScanFailed(errorCode: Int) { close(IllegalStateException("Bluetooth scan failed (code $errorCode)")) }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        awaitClose { runCatching { scanner.stopScan(callback) } }
    }

    /** True when the module is heard advertising within [timeoutMs]. */
    suspend fun isAdvertising(module: BleModule, timeoutMs: Long = 6_000): Boolean {
        val scanner = adapter?.bluetoothLeScanner ?: return false
        return withTimeoutOrNull(timeoutMs) {
            callbackFlow {
                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) { trySend(Unit) }
                    override fun onScanFailed(errorCode: Int) { close() }
                }
                val filter = android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(module.address).build()
                scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
                awaitClose { runCatching { scanner.stopScan(callback) } }
            }.first()
            true
        } ?: false
    }

    suspend fun connect(module: BleModule): BleLink = GattLink.open(context, adapter ?: error("Bluetooth is not available"), module.address)
}

/** A connected module: MTU negotiated, notifications on. */
@SuppressLint("MissingPermission")
internal class GattLink private constructor(
    private val gatt: BluetoothGatt,
    private val write: BluetoothGattCharacteristic,
    private val notifications: Channel<ByteArray>,
    private val written: Channel<Int>,
    override val chunkSize: Int,
) : BleLink {
    /** Setup steps, answered by the stack's callbacks. Once connected, only the two channels above matter. */
    private sealed interface Step {
        data class State(val connected: Boolean) : Step
        data class Mtu(val mtu: Int, val status: Int) : Step
        data class Services(val status: Int) : Step
        data class Descriptor(val status: Int) : Step
    }

    override suspend fun write(chunk: ByteArray) {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        val started = if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(write, chunk, type) == 0
        else { @Suppress("DEPRECATION") write.writeType = type; @Suppress("DEPRECATION") write.value = chunk; @Suppress("DEPRECATION") gatt.writeCharacteristic(write) }
        check(started) { "the write was not accepted" }
        // Wait for the stack to hand the chunk over before sending the next, so writes cannot overtake each other.
        val status = withTimeout(5_000) { written.receive() }
        check(status == BluetoothGatt.GATT_SUCCESS) { "write failed (status $status)" }
    }

    /** Throws when the device has closed the link. */
    override suspend fun nextChunk(timeoutMs: Long): ByteArray? = withTimeoutOrNull(timeoutMs) { notifications.receive() }

    override fun close() {
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
        notifications.close(); written.close()
    }

    companion object {
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private suspend inline fun <reified T : Step> await(steps: Channel<Step>, timeoutMs: Long, what: String): T = withTimeout(timeoutMs) {
            var found: T? = null
            while (found == null) {
                val e = steps.receive()
                if (e is T) found = e
                else if (e is Step.State && !e.connected) throw IllegalStateException("the device closed the link during $what")
            }
            found
        }

        suspend fun open(context: Context, adapter: BluetoothAdapter, address: String): GattLink {
            val steps = Channel<Step>(Channel.UNLIMITED)
            val notifications = Channel<ByteArray>(Channel.UNLIMITED)
            val written = Channel<Int>(Channel.UNLIMITED)
            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    val connected = newState == BluetoothProfile.STATE_CONNECTED
                    steps.trySend(Step.State(connected))
                    if (!connected) {
                        val cause = LinkClosedException()
                        notifications.close(cause); written.close(cause)
                    }
                }
                override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { steps.trySend(Step.Mtu(mtu, status)) }
                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { steps.trySend(Step.Services(status)) }
                override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { steps.trySend(Step.Descriptor(status)) }
                override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { written.trySend(status) }
                override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { notifications.trySend(value) }
                @Deprecated("Used below Android 13")
                override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                    @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT < 33) c.value?.let { notifications.trySend(it) }
                }
            }
            val gatt = adapter.getRemoteDevice(address).connectGatt(context, false, callback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
            try {
                await<Step.State>(steps, 20_000, "connecting")
                delay(300)                                      // some phones need a moment before the first request
                var mtu = 23
                if (gatt.requestMtu(247)) {
                    val m = runCatching { await<Step.Mtu>(steps, 5_000, "MTU") }.getOrNull()
                    if (m != null && m.status == BluetoothGatt.GATT_SUCCESS) mtu = m.mtu
                }
                check(gatt.discoverServices()) { "service discovery did not start" }
                check(await<Step.Services>(steps, 10_000, "service discovery").status == BluetoothGatt.GATT_SUCCESS) { "service discovery failed" }
                val service = gatt.getService(UUID.fromString(TuyaBle.SERVICE_UUID)) ?: error("the device has no 0xFD50 service")
                val write = service.getCharacteristic(UUID.fromString(TuyaBle.WRITE_UUID)) ?: error("no write characteristic")
                val notify = service.getCharacteristic(UUID.fromString(TuyaBle.NOTIFY_UUID)) ?: error("no notify characteristic")
                check(gatt.setCharacteristicNotification(notify, true)) { "could not enable notifications" }
                val cccd = notify.getDescriptor(CCCD) ?: error("no notification descriptor")
                val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                val started = if (Build.VERSION.SDK_INT >= 33) gatt.writeDescriptor(cccd, enable) == 0
                else { @Suppress("DEPRECATION") cccd.value = enable; @Suppress("DEPRECATION") gatt.writeDescriptor(cccd) }
                check(started) { "could not write the notification descriptor" }
                check(await<Step.Descriptor>(steps, 5_000, "enabling notifications").status == BluetoothGatt.GATT_SUCCESS) { "notifications refused" }
                return GattLink(gatt, write, notifications, written, maxOf(20, minOf(mtu - 3, 243)))
            } catch (e: Throwable) {
                runCatching { gatt.disconnect() }; runCatching { gatt.close() }
                throw e
            }
        }
    }
}
