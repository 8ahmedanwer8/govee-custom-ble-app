package com.local.goveeble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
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
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.local.goveeble.GoveeCrypto.toHex
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class ScannedBulb(
    val name: String,
    val address: String,
    val rssi: Int
)

/**
 * Lightweight Android BLE manager for Govee H6008 bulbs.
 * - Supports a persistent encrypted session for instant interactive UI control.
 * - Supports one-shot blocking sends for background AlarmManager timers.
 */
@SuppressLint("MissingPermission")
class GoveeBleManager(private val context: Context) {

    private val tag = "GoveeBleManager"
    private val cccdUuid: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager.adapter

    private val bleLock = Any()
    private var activeScanCallback: ScanCallback? = null

    // Persistent interactive session state
    private var sessionGatt: BluetoothGatt? = null
    private var sessionMac: String? = null
    private var sessionWriteChar: BluetoothGattCharacteristic? = null
    private var sessionKey: ByteArray? = null
    private var sessionReady: Boolean = false
    private var writeAckLatch: CountDownLatch? = null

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
                    rawName.startsWith("GVH", ignoreCase = true) ||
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

    fun disconnectSession() {
        synchronized(bleLock) {
            closeSessionLocked()
        }
    }

    private fun closeSessionLocked() {
        sessionReady = false
        sessionWriteChar = null
        sessionKey = null
        sessionMac = null
        try {
            sessionGatt?.disconnect()
            sessionGatt?.close()
        } catch (_: Exception) {
        }
        sessionGatt = null
    }

    /**
     * Sends [packets] using the persistent encrypted BLE session (connecting & handshaking
     * automatically if not already connected). Safe to call from a background thread.
     */
    fun sendWithSessionBlocking(
        macAddress: String,
        packets: List<ByteArray>,
        timeoutSeconds: Long = 10L
    ): Boolean = synchronized(bleLock) {
        if (!sessionReady || sessionMac != macAddress || sessionGatt == null || sessionWriteChar == null) {
            if (!connectAndHandshakeLocked(macAddress, timeoutSeconds)) {
                return@synchronized false
            }
        }

        val gatt = sessionGatt ?: return@synchronized false
        val ch = sessionWriteChar ?: return@synchronized false
        val key = sessionKey

        for ((idx, plain) in packets.withIndex()) {
            val wire = if (key != null) GoveeCrypto.encryptFrame(key, plain) else plain
            Log.d(tag, "TX[$idx] enc=${key != null} plain=[${plain.toHex()}] wire=[${wire.toHex()}]")
            val latch = CountDownLatch(1)
            writeAckLatch = latch
            if (!writeCharacteristicCompat(gatt, ch, wire)) {
                Log.e(tag, "writeCharacteristic failed; resetting session")
                closeSessionLocked()
                return@synchronized false
            }
            latch.await(2, TimeUnit.SECONDS)
            if (idx + 1 < packets.size) {
                Thread.sleep(90L)
            }
        }
        true
    }

    /**
     * One-shot send for background TimerService: connects, sends, then disconnects cleanly.
     */
    fun sendPacketsBlocking(
        macAddress: String,
        packets: List<ByteArray>,
        timeoutSeconds: Long = 15L
    ): Boolean = synchronized(bleLock) {
        try {
            closeSessionLocked()
            if (!connectAndHandshakeLocked(macAddress, timeoutSeconds)) {
                return@synchronized false
            }
            val gatt = sessionGatt ?: return@synchronized false
            val ch = sessionWriteChar ?: return@synchronized false
            val key = sessionKey
            for ((idx, plain) in packets.withIndex()) {
                val wire = if (key != null) GoveeCrypto.encryptFrame(key, plain) else plain
                Log.d(tag, "TX_BG[$idx] enc=${key != null} plain=[${plain.toHex()}]")
                val latch = CountDownLatch(1)
                writeAckLatch = latch
                if (!writeCharacteristicCompat(gatt, ch, wire)) {
                    return@synchronized false
                }
                latch.await(2, TimeUnit.SECONDS)
                Thread.sleep(150L)
            }
            true
        } finally {
            closeSessionLocked()
        }
    }

    private enum class HandshakeStage {
        ENABLING_NOTIFY,
        HANDSHAKE_STEP1,
        HANDSHAKE_STEP2,
        READY
    }

    private fun connectAndHandshakeLocked(macAddress: String, timeoutSeconds: Long): Boolean {
        closeSessionLocked()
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

        val readyLatch = CountDownLatch(1)
        var stage = HandshakeStage.ENABLING_NOTIFY
        var discoverStarted = false
        var notifyStarted = false
        var step1Started = false
        var timeoutRunnable: Runnable? = null

        fun cancelTimeout() {
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable = null
        }

        fun markReady() {
            cancelTimeout()
            stage = HandshakeStage.READY
            sessionReady = true
            sessionMac = macAddress
            readyLatch.countDown()
        }

        fun startStep1(gatt: BluetoothGatt) {
            if (step1Started) return
            step1Started = true
            val ch = sessionWriteChar ?: run {
                readyLatch.countDown()
                return
            }
            stage = HandshakeStage.HANDSHAKE_STEP1
            val step1 = GoveeCrypto.handshakeStep1()
            Log.d(tag, "TX handshake e701 wire=[${step1.toHex()}]")
            if (!writeCharacteristicCompat(gatt, ch, step1)) {
                readyLatch.countDown()
                return
            }
            val fallback = Runnable {
                if (stage == HandshakeStage.HANDSHAKE_STEP1) {
                    Log.w(tag, "No handshake reply within 1.5s; using plaintext")
                    sessionKey = null
                    markReady()
                }
            }
            timeoutRunnable = fallback
            mainHandler.postDelayed(fallback, 1500L)
        }

        fun handleNotify(gatt: BluetoothGatt, raw: ByteArray) {
            if (raw.size != 20) return
            when (stage) {
                HandshakeStage.HANDSHAKE_STEP1 -> {
                    val dec = GoveeCrypto.decryptFrame(GoveeCrypto.PSK, raw)
                    Log.d(tag, "RX e701 dec=[${dec.toHex()}] xorOk=${GoveeCrypto.hasValidChecksum(dec)}")
                    if ((dec[0].toInt() and 0xFF) == 0xE7) {
                        cancelTimeout()
                        sessionKey = dec.copyOfRange(2, 18)
                        Log.i(tag, "Negotiated sessionKey=[${sessionKey!!.toHex()}]")
                        stage = HandshakeStage.HANDSHAKE_STEP2
                        val ch = sessionWriteChar ?: return
                        val step2 = GoveeCrypto.handshakeStep2()
                        Log.d(tag, "TX handshake e702")
                        writeCharacteristicCompat(gatt, ch, step2)
                    }
                }
                HandshakeStage.HANDSHAKE_STEP2 -> {
                    val dec = GoveeCrypto.decryptFrame(GoveeCrypto.PSK, raw)
                    Log.d(tag, "RX e702 dec=[${dec.toHex()}]")
                    markReady()
                }
                HandshakeStage.READY -> {
                    val k = sessionKey
                    if (k != null) {
                        val dec = GoveeCrypto.decryptFrame(k, raw)
                        Log.d(tag, "RX ack dec=[${dec.toHex()}]")
                    }
                }
                else -> {}
            }
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                Log.d(tag, "onConnectionStateChange status=$status newState=$newState")
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    sessionReady = false
                    writeAckLatch?.countDown()
                    readyLatch.countDown()
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!discoverStarted) {
                        discoverStarted = true
                        gatt.discoverServices()
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    readyLatch.countDown()
                    return
                }
                val service = gatt.getService(GoveeProtocol.SERVICE_UUID)
                val writeCh = service?.getCharacteristic(GoveeProtocol.WRITE_CHAR_UUID)
                    ?: gatt.services.firstNotNullOfOrNull { it.getCharacteristic(GoveeProtocol.WRITE_CHAR_UUID) }
                val notifyCh = service?.getCharacteristic(GoveeProtocol.NOTIFY_CHAR_UUID)
                    ?: gatt.services.firstNotNullOfOrNull { it.getCharacteristic(GoveeProtocol.NOTIFY_CHAR_UUID) }

                if (writeCh == null) {
                    Log.e(tag, "Write characteristic ...2b11 not found")
                    readyLatch.countDown()
                    return
                }
                sessionWriteChar = writeCh

                if (notifyCh != null && !notifyStarted) {
                    notifyStarted = true
                    gatt.setCharacteristicNotification(notifyCh, true)
                    val cccd = notifyCh.getDescriptor(cccdUuid)
                    if (cccd != null) {
                        stage = HandshakeStage.ENABLING_NOTIFY
                        if (writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                            return
                        }
                    }
                }
                if (!notifyStarted) {
                    startStep1(gatt)
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (stage == HandshakeStage.ENABLING_NOTIFY) {
                    mainHandler.postDelayed({ startStep1(gatt) }, 80L)
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleNotify(gatt, value)
            }

            @Deprecated("Deprecated in Android 13+")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    characteristic.value?.let { handleNotify(gatt, it) }
                }
            }

            @Deprecated("Deprecated in Android 13+")
            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (stage == HandshakeStage.HANDSHAKE_STEP2) {
                    mainHandler.postDelayed({
                        if (stage == HandshakeStage.HANDSHAKE_STEP2) markReady()
                    }, 200L)
                } else if (stage == HandshakeStage.READY) {
                    writeAckLatch?.countDown()
                }
            }
        }

        sessionGatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        readyLatch.await(timeoutSeconds, TimeUnit.SECONDS)
        cancelTimeout()

        if (!sessionReady) {
            closeSessionLocked()
            return false
        }
        return true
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

    @Suppress("DEPRECATION")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
    }
}
