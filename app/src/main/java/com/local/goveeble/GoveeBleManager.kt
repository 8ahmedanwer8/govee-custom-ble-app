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
 * Automatically performs Govee's encrypted session handshake (e701/e702 + AES-ECB/RC4),
 * falling back to plaintext for older non-encrypted Govee bulbs.
 */
@SuppressLint("MissingPermission")
class GoveeBleManager(private val context: Context) {

    private val tag = "GoveeBleManager"
    private val cccdUuid: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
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

    private enum class Stage {
        ENABLING_NOTIFY,
        HANDSHAKE_STEP1,
        HANDSHAKE_STEP2,
        SENDING_COMMANDS,
        DONE
    }

    /**
     * Connects to [macAddress], subscribes to ...2b10 notifications, negotiates a
     * Govee encrypted session key via e701/e702, writes all [packets] (encrypted with
     * session key, or plaintext fallback), then cleanly disconnects.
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
        var stage = Stage.ENABLING_NOTIFY
        var sessionKey: ByteArray? = null
        var nextIndex = 0
        var handshakeTimeoutRunnable: Runnable? = null

        fun cancelHandshakeTimeout() {
            handshakeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            handshakeTimeoutRunnable = null
        }

        fun sendNextCommand(gatt: BluetoothGatt) {
            val ch = writeCharRef ?: run {
                doneLatch.countDown()
                return
            }
            if (nextIndex >= packets.size) {
                stage = Stage.DONE
                succeeded = true
                // Brief pause so final WRITE_NO_RESPONSE flushes before disconnect
                mainHandler.postDelayed({ doneLatch.countDown() }, 180L)
                return
            }
            val plain = packets[nextIndex]
            nextIndex++
            val key = sessionKey
            val wirePayload = if (key != null) {
                GoveeCrypto.encryptFrame(key, plain)
            } else {
                plain
            }
            Log.d(tag, "TX cmd[${nextIndex - 1}] enc=${key != null} plain=[${plain.toHex()}] wire=[${wirePayload.toHex()}]")
            if (!writeCharacteristicCompat(gatt, ch, wirePayload)) {
                Log.e(tag, "writeCharacteristic failed at cmd ${nextIndex - 1}")
                doneLatch.countDown()
            }
        }

        fun startHandshakeStep1(gatt: BluetoothGatt) {
            val ch = writeCharRef ?: run {
                doneLatch.countDown()
                return
            }
            stage = Stage.HANDSHAKE_STEP1
            val step1 = GoveeCrypto.handshakeStep1()
            Log.d(tag, "TX handshake e701 wire=[${step1.toHex()}]")
            if (!writeCharacteristicCompat(gatt, ch, step1)) {
                Log.e(tag, "Failed to write handshake step 1")
                doneLatch.countDown()
                return
            }
            // If bulb doesn't reply with an encrypted handshake within 1.5s, fall back to plaintext
            val fallback = Runnable {
                if (stage == Stage.HANDSHAKE_STEP1) {
                    Log.w(tag, "No handshake reply within 1.5s; falling back to plaintext")
                    stage = Stage.SENDING_COMMANDS
                    sendNextCommand(gatt)
                }
            }
            handshakeTimeoutRunnable = fallback
            mainHandler.postDelayed(fallback, 1500L)
        }

        fun handleNotification(gatt: BluetoothGatt, raw: ByteArray) {
            Log.d(tag, "RX notify (${raw.size}B) raw=[${raw.toHex()}] stage=$stage")
            if (raw.size != 20) return

            if (stage == Stage.HANDSHAKE_STEP1) {
                val dec = GoveeCrypto.decryptFrame(GoveeCrypto.PSK, raw)
                Log.d(tag, "RX notify PSK-decrypted=[${dec.toHex()}] xorOk=${GoveeCrypto.hasValidChecksum(dec)}")
                val op0 = dec[0].toInt() and 0xFF
                val op1 = dec[1].toInt() and 0xFF
                if (op0 == 0xE7 && (op1 == 0x01 || op1 == 0x02)) {
                    cancelHandshakeTimeout()
                    sessionKey = dec.copyOfRange(2, 18)
                    Log.i(tag, "Negotiated sessionKey=[${sessionKey!!.toHex()}]")
                    stage = Stage.HANDSHAKE_STEP2
                    val ch = writeCharRef ?: return
                    val step2 = GoveeCrypto.handshakeStep2()
                    Log.d(tag, "TX handshake e702 wire=[${step2.toHex()}]")
                    if (!writeCharacteristicCompat(gatt, ch, step2)) {
                        Log.e(tag, "Failed to write handshake step 2")
                        doneLatch.countDown()
                    }
                }
            } else if (stage == Stage.HANDSHAKE_STEP2) {
                val decPsk = GoveeCrypto.decryptFrame(GoveeCrypto.PSK, raw)
                Log.d(tag, "RX step2 PSK-decrypted=[${decPsk.toHex()}]")
                stage = Stage.SENDING_COMMANDS
                mainHandler.postDelayed({ sendNextCommand(gatt) }, 100L)
            }
        }

        val gattCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                Log.d(tag, "onConnectionStateChange status=$status newState=$newState")
                if (status != BluetoothGatt.GATT_SUCCESS) {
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
                Log.d(tag, "onServicesDiscovered status=$status")
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    doneLatch.countDown()
                    return
                }
                val service = gatt.getService(GoveeProtocol.SERVICE_UUID)
                val writeCh = service?.getCharacteristic(GoveeProtocol.WRITE_CHAR_UUID)
                    ?: gatt.services.firstNotNullOfOrNull { it.getCharacteristic(GoveeProtocol.WRITE_CHAR_UUID) }
                val notifyCh = service?.getCharacteristic(GoveeProtocol.NOTIFY_CHAR_UUID)
                    ?: gatt.services.firstNotNullOfOrNull { it.getCharacteristic(GoveeProtocol.NOTIFY_CHAR_UUID) }

                if (writeCh == null) {
                    Log.e(tag, "Govee write characteristic ...2b11 not found")
                    doneLatch.countDown()
                    return
                }
                writeCharRef = writeCh

                if (notifyCh != null) {
                    gatt.setCharacteristicNotification(notifyCh, true)
                    val cccd = notifyCh.getDescriptor(cccdUuid)
                    if (cccd != null) {
                        stage = Stage.ENABLING_NOTIFY
                        if (!writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                            Log.w(tag, "CCCD write failed; starting handshake directly")
                            startHandshakeStep1(gatt)
                        }
                        return
                    }
                }
                startHandshakeStep1(gatt)
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                Log.d(tag, "onDescriptorWrite status=$status")
                if (stage == Stage.ENABLING_NOTIFY) {
                    mainHandler.postDelayed({ startHandshakeStep1(gatt) }, 100L)
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleNotification(gatt, value)
            }

            @Deprecated("Deprecated in Android 13+")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    characteristic.value?.let { handleNotification(gatt, it) }
                }
            }

            @Deprecated("Deprecated in Android 13+")
            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                Log.d(tag, "onCharacteristicWrite status=$status stage=$stage")
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    doneLatch.countDown()
                    return
                }
                when (stage) {
                    Stage.HANDSHAKE_STEP2 -> {
                        // Some firmware doesn't send a reply to e702; proceed after short delay
                        mainHandler.postDelayed({
                            if (stage == Stage.HANDSHAKE_STEP2) {
                                stage = Stage.SENDING_COMMANDS
                                sendNextCommand(gatt)
                            }
                        }, 200L)
                    }
                    Stage.SENDING_COMMANDS -> {
                        mainHandler.postDelayed({ sendNextCommand(gatt) }, 120L)
                    }
                    else -> {}
                }
            }
        }

        try {
            gattRef = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            doneLatch.await(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.e(tag, "BLE send exception: ${e.message}")
        } finally {
            cancelHandshakeTimeout()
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
