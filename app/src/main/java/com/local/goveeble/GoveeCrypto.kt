package com.local.goveeble

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Govee BLE hybrid encryption (AES-128-ECB on bytes 0..15 + RC4 on bytes 16..19)
 * used by newer/Matter-edition Govee BLE bulbs (H6008 / H600B family).
 */
object GoveeCrypto {

    val PSK: ByteArray = "MakingLifeSmarte".toByteArray(Charsets.US_ASCII)

    fun encryptFrame(key: ByteArray, plain20: ByteArray): ByteArray {
        require(plain20.size == 20) { "Govee frame must be 20 bytes" }
        val aesOut = aesEcb(Cipher.ENCRYPT_MODE, key, plain20.copyOfRange(0, 16))
        val rc4Out = rc4(key, plain20.copyOfRange(16, 20))
        return aesOut + rc4Out
    }

    fun decryptFrame(key: ByteArray, cipher20: ByteArray): ByteArray {
        require(cipher20.size == 20) { "Govee frame must be 20 bytes" }
        val aesOut = aesEcb(Cipher.DECRYPT_MODE, key, cipher20.copyOfRange(0, 16))
        val rc4Out = rc4(key, cipher20.copyOfRange(16, 20))
        return aesOut + rc4Out
    }

    /** Builds 20-byte handshake packet with XOR checksum at byte 19. */
    fun buildRawPacket(vararg bytes: Int): ByteArray {
        val frame = ByteArray(20)
        for (i in bytes.indices) {
            if (i < 19) frame[i] = (bytes[i] and 0xFF).toByte()
        }
        var xor = 0
        for (i in 0 until 19) xor = xor xor (frame[i].toInt() and 0xFF)
        frame[19] = (xor and 0xFF).toByte()
        return frame
    }

    fun handshakeStep1(): ByteArray = encryptFrame(PSK, buildRawPacket(0xE7, 0x01))

    fun handshakeStep2(): ByteArray = encryptFrame(PSK, buildRawPacket(0xE7, 0x02))

    fun hasValidChecksum(frame: ByteArray): Boolean {
        if (frame.size != 20) return false
        var xor = 0
        for (i in 0 until 19) xor = xor xor (frame[i].toInt() and 0xFF)
        return (xor and 0xFF) == (frame[19].toInt() and 0xFF)
    }

    private fun aesEcb(mode: Int, key: ByteArray, block16: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"))
        return cipher.doFinal(block16)
    }

    private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }
        val out = ByteArray(data.size)
        var i = 0
        j = 0
        for (k in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
            val keystream = s[(s[i] + s[j]) and 0xFF]
            out[k] = ((data[k].toInt() and 0xFF) xor keystream).toByte()
        }
        return out
    }

    fun ByteArray.toHex(): String = joinToString(" ") { "%02x".format(it) }
}
