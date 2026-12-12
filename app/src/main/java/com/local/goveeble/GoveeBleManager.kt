package com.local.goveeble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class ScannedBulb(
    val name: String,
    val address: String,
    val rssi: Int
)

/**
 * Lightweight, dependency-free Android BLE manager for Govee H6008 bulbs.
 * Supports both interactive scanning/control and blocking one-shot sends for alarms.
 */
@SuppressLint("MissingPermission")
class GoveeBleManager(private val context: Context) {

    private val tag = "GoveeBleManager"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager.adapter

    private var activeScanCallback: ScanCallback? = null

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    fun startScan(
        showAllDevices: Boolean = false,
        durationMs: Long = 10_000L,
        onDeviceFound: (ScannedBulb) -> Unit,
        onScanFinished: () -> Unit
    ) {
        stopScan()
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            onScanFinished()
            return
        }

        val seen = LinkedHashMap<String, ScannedBulb>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val rawName = result.scanRecord?.deviceName ?: device.name ?: ""
                val isGovee = rawName.contains("Govee", ignoreCase = true) ||
                    rawName.contains("ihoment", ignoreCase = true) ||
                    rawName.contains("H6008", ignoreCase = true) ||
                    (result.scanRecord?.serviceUuids?.any { it.uuid == GoveeProtocol.SERVICE_UUID } == true)

                if (!showAllDevices && !isGovee) return

                val displayName = rawName.ifBlank { "Unknown (${device.address})" }
                val bulb = ScannedBulb(displayName, device.address, result.rssi)
                val prev = seen[device.address]
                if (prev == null || prev.name != bulb.name) {
                    seen[device.address] = bulb
                    mainHandler.post { onDeviceFound(bulb) }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(tag, "BLE scan failed: $errorCode")
                mainHandler.post { onScanFinished() }
            }
        }

        activeScanCallback = callback
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner.startScan(null, settings, callback)
        mainHandler.postDelayed({
            stopScan()
            onScanFinished()
        }, durationMs)
    }

    fun stopScan() {
        val cb = activeScanCallback ?: return
        activeScanCallback = null
        try {
            adapter?.bluetoothLeScanner?.stopScan(cb)
        } catch (e: Exception) {
            Log.w(tag, "stopScan ignored: ${e.message}")
        }
    }

    /**
     * Connects to [macAddress], discovers Govee's GATT write characteristic,
     * writes every packet in [packets] in order, then cleanly disconnects.
     *
     * Safe to call from a background thread (e.g. TimerService or worker thread).
     */
    fun sendPacketsBlocking(
        macAddress: String,
        packets: List<ByteArray>,
        timeoutSeconds: Long = 15L
    ): Boolean {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            Log.e(tag, "Bluetooth is disabled or unavailable")
            return false
        }

        val device: BluetoothDevice = try {
            btAdapter.getRemoteDevice(macAddress)
        } catch (e: IllegalArgumentException) {
            Log.e(tag, "Invalid MAC address: $macAddress")
            return false
        }

        val doneLatch = CountDownLatch(1)
        var succeeded = false
        var gattRef: BluetoothGatt? = null
        var writeCharRef: BluetoothGattCharacteristic? = null
        var nextIndex = 0

        fun writeNext(gatt: BluetoothGatt) {
            val ch = writeCharRef ?: run {
                doneLatch.countDown()
                return
            }
            if (nextIndex >= packets.size) {
                succeeded = true
                doneLatch.countDown()
                return
            }
            val payload = packets[nextIndex]
            nextIndex++
            val started = writeCharacteristicCompat(gatt, ch, payload)
            if (!started) {
                Log.e(tag, "writeCharacteristic failed to start at index ${nextIndex - 1}")
                doneLatch.countDown()
            }
        }

        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.e(tag, "GATT connection error: status=$status")
                    doneLatch.countDown()
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    doneLatch.countDown()
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.e(tag, "Service discovery failed: $status")
                    doneLatch.countDown()
                    return
                }
                val service = gatt.getService(GoveeProtocol.SERVICE_UUID)
                val ch = service?.getCharacteristic(GoveeProtocol.WRITE_CHAR_UUID)
                    ?: gatt.services.firstNotNullOfOrNull { it.getCharacteristic(GoveeProtocol.WRITE_CHAR_UUID) }

                if (ch == null) {
                    Log.e(tag, "Govee write characteristic not found")
                    doneLatch.countDown()
                    return
                }
                writeCharRef = ch
                writeNext(gatt)
            }

            @Deprecated("Deprecated in Android 13+")
            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    Log.e(tag, "Characteristic write error: $status")
                    doneLatch.countDown()
                    return
                }
                // Small 120ms spacing so the bulb processes multi-packet sequences cleanly
                mainHandler.postDelayed({ writeNext(gatt) }, 120L)
            }
        }

        try {
            gattRef = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            doneLatch.await(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.e(tag, "BLE send exception: ${e.message}")
        } finally {
            try {
                gattRef?.disconnect()
                gattRef?.close()
            } catch (_: Exception) {
            }
        }

        return succeeded
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray
    ): Boolean {
        val writeType = if (
            (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        ) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, payload, writeType) == BluetoothGatt.GATT_SUCCESS
        } else {
            characteristic.writeType = writeType
            characteristic.value = payload
            gatt.writeCharacteristic(characteristic)
        }
    }
}
