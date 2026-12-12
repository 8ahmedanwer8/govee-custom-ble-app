package com.local.goveeble

import android.content.Context
import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

enum class LightMode {
    WHITE,
    COLOR
}

data class BulbSchedule(
    val id: Int,
    val enabled: Boolean,
    val hour: Int,
    val minute: Int,
    /** Bitmask: bit 0 = Sun, bit 1 = Mon, ..., bit 6 = Sat. 0x7F = every day. */
    val daysMask: Int = 0x7F,
    val powerOn: Boolean = true,
    val brightness: Int = 80,
    val mode: LightMode = LightMode.WHITE,
    val kelvin: Int = 3000,
    val rgb: Int = Color.rgb(255, 180, 100)
) {
    fun formattedTime(): String {
        val h12 = when {
            hour == 0 -> 12
            hour > 12 -> hour - 12
            else -> hour
        }
        val amPm = if (hour < 12) "AM" else "PM"
        return String.format(Locale.US, "%d:%02d %s", h12, minute, amPm)
    }

    fun formattedDays(): String {
        if (daysMask == 0x7F) return "Every day"
        if (daysMask == 0x3E) return "Weekdays"
        if (daysMask == 0x41) return "Weekends"
        val labels = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        val selected = labels.indices.filter { (daysMask and (1 shl it)) != 0 }.map { labels[it] }
        return if (selected.isEmpty()) "Once" else selected.joinToString(", ")
    }

    fun actionSummary(): String {
        if (!powerOn) return "Turn OFF"
        val tone = if (mode == LightMode.WHITE) "${kelvin}K White" else "Color"
        return "Turn ON • $brightness% • $tone"
    }

    /** Computes the next epoch millis when this schedule should fire. */
    fun nextTriggerTimeMillis(nowMillis: Long = System.currentTimeMillis()): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= nowMillis + 1000L) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        if (daysMask != 0 && daysMask != 0x7F) {
            for (i in 0 until 7) {
                val dayBit = cal.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY // 0..6
                if ((daysMask and (1 shl dayBit)) != 0) {
                    return cal.timeInMillis
                }
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return cal.timeInMillis
    }

    fun toPackets(): List<ByteArray> {
        if (!powerOn) {
            return listOf(GoveeProtocol.power(false))
        }
        val colorPacket = if (mode == LightMode.WHITE) {
            GoveeProtocol.whiteKelvin(kelvin)
        } else {
            GoveeProtocol.rgb(rgb)
        }
        return listOf(
            GoveeProtocol.power(true),
            colorPacket,
            GoveeProtocol.brightness(brightness)
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("enabled", enabled)
        put("hour", hour)
        put("minute", minute)
        put("daysMask", daysMask)
        put("powerOn", powerOn)
        put("brightness", brightness)
        put("mode", mode.name)
        put("kelvin", kelvin)
        put("rgb", rgb)
    }

    companion object {
        fun fromJson(obj: JSONObject): BulbSchedule = BulbSchedule(
            id = obj.getInt("id"),
            enabled = obj.optBoolean("enabled", true),
            hour = obj.getInt("hour"),
            minute = obj.getInt("minute"),
            daysMask = obj.optInt("daysMask", 0x7F),
            powerOn = obj.optBoolean("powerOn", true),
            brightness = obj.optInt("brightness", 80),
            mode = runCatching { LightMode.valueOf(obj.optString("mode", "WHITE")) }
                .getOrDefault(LightMode.WHITE),
            kelvin = obj.optInt("kelvin", 3000),
            rgb = obj.optInt("rgb", Color.rgb(255, 180, 100))
        )
    }
}

class ScheduleStore(context: Context) {
    private val prefs = context.getSharedPreferences("govee_ble_prefs", Context.MODE_PRIVATE)

    var bulbAddress: String?
        get() = prefs.getString("bulb_address", null)
        set(value) = prefs.edit().putString("bulb_address", value).apply()

    var bulbName: String?
        get() = prefs.getString("bulb_name", null)
        set(value) = prefs.edit().putString("bulb_name", value).apply()

    fun getSchedules(): MutableList<BulbSchedule> {
        val raw = prefs.getString("schedules", "[]") ?: "[]"
        val list = mutableListOf<BulbSchedule>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                list.add(BulbSchedule.fromJson(arr.getJSONObject(i)))
            }
        } catch (_: Exception) {
        }
        return list.sortedWith(compareBy<BulbSchedule> { it.hour }.thenBy { it.minute }).toMutableList()
    }

    fun saveSchedules(schedules: List<BulbSchedule>) {
        val arr = JSONArray()
        schedules.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("schedules", arr.toString()).apply()
    }

    fun nextId(): Int {
        val next = prefs.getInt("next_schedule_id", 100) + 1
        prefs.edit().putInt("next_schedule_id", next).apply()
        return next
    }
}
