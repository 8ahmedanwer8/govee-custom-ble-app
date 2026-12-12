package com.local.goveeble

import android.graphics.Color
import java.util.UUID
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Govee H6008 (and compatible RGBWW BLE bulbs) 20-byte GATT command builder.
 *
 * Packet layout:
 *  Byte 0:     0x33 (command header)
 *  Byte 1:     command ID (0x01=power, 0x04=brightness, 0x05=color/white)
 *  Bytes 2-18: payload, zero-padded
 *  Byte 19:    XOR checksum of bytes 0..18
 */
object GoveeProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d1910")
    val WRITE_CHAR_UUID: UUID = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d2b11")
    val NOTIFY_CHAR_UUID: UUID = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d2b10")

    private const val HEADER: Byte = 0x33

    private fun buildPacket(vararg payload: Int): ByteArray {
        val frame = ByteArray(20)
        frame[0] = HEADER
        for (i in payload.indices) {
            if (i + 1 < 19) {
                frame[i + 1] = (payload[i] and 0xFF).toByte()
            }
        }
        var xor = 0
        for (i in 0 until 19) {
            xor = xor xor (frame[i].toInt() and 0xFF)
        }
        frame[19] = (xor and 0xFF).toByte()
        return frame
    }

    fun power(on: Boolean): ByteArray =
        buildPacket(0x01, if (on) 0x01 else 0x00)

    /** Brightness percentage 0..100 mapped to H6008 0x00..0xFE (0..254) full scale. */
    fun brightness(percent: Int): ByteArray {
        val clamped = percent.coerceIn(0, 100)
        val scaled = (clamped * 254) / 100
        return buildPacket(0x04, scaled)
    }

    /** Direct RGB color (H6008 / H600B RGBWW bulbs use subcommand 0x0D). */
    fun rgb(r: Int, g: Int, b: Int): ByteArray =
        buildPacket(
            0x05,
            0x0D,
            r.coerceIn(0, 255),
            g.coerceIn(0, 255),
            b.coerceIn(0, 255)
        )

    fun rgb(colorInt: Int): ByteArray =
        rgb(Color.red(colorInt), Color.green(colorInt), Color.blue(colorInt))

    /**
     * Dedicated 800-lumen Warm-to-Cool White LEDs (2700K..6500K) via 33 05 0D:
     * Bytes 3..5 = FF FF FF, Byte 6 = 0x01 (white temp mode),
     * Bytes 7..8 = 16-bit big-endian Kelvin (0x0A8C = 2700K .. 0x1964 = 6500K).
     */
    fun whiteKelvin(kelvin: Int): ByteArray {
        val k = kelvin.coerceIn(2700, 6500)
        val kHi = (k shr 8) and 0xFF
        val kLo = k and 0xFF
        return buildPacket(
            0x05,
            0x0D,
            0xFF,
            0xFF,
            0xFF,
            0x01,
            kHi,
            kLo
        )
    }

    /** Standard Tanner Helland Kelvin-to-RGB approximation. */
    fun kelvinToRgb(kelvin: Int): Triple<Int, Int, Int> {
        val temp = kelvin.coerceIn(2700, 6500) / 100.0
        val r = 255.0
        val g = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(0.0, 255.0)
        val b = if (temp <= 19.0) {
            0.0
        } else {
            (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(0.0, 255.0)
        }
        return Triple(r.roundToInt(), g.roundToInt(), b.roundToInt())
    }
}
