package com.local.goveeble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors

/**
 * Short-lived foreground service started by TimerReceiver when a scheduled alarm fires.
 * Connects to the saved Govee bulb over BLE, sends the scheduled commands (with retries),
 * re-arms the next occurrence, and stops itself.
 */
class TimerService : Service() {

    private val tag = "TimerService"
    private val executor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val scheduleId = intent?.getIntExtra(AlarmScheduler.EXTRA_SCHEDULE_ID, -1) ?: -1
        startAsForeground("Running Govee bulb timer...")

        executor.execute {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "goveeble:timer")
            wakeLock.acquire(45_000L)
            try {
                executeSchedule(scheduleId)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun executeSchedule(scheduleId: Int) {
        val store = ScheduleStore(this)
        val mac = store.bulbAddress
        val schedule = store.getSchedules().firstOrNull { it.id == scheduleId }

        if (schedule == null) {
            Log.w(tag, "Schedule $scheduleId not found")
            return
        }

        // Re-arm for the next scheduled day immediately
        if (schedule.enabled && schedule.daysMask != 0) {
            AlarmScheduler.scheduleOne(this, schedule)
        } else if (schedule.daysMask == 0) {
            val updated = store.getSchedules().map {
                if (it.id == schedule.id) it.copy(enabled = false) else it
            }
            store.saveSchedules(updated)
        }

        if (mac.isNullOrBlank()) {
            Log.w(tag, "No Govee bulb paired yet")
            return
        }

        val ble = GoveeBleManager(this)
        val packets = schedule.toPackets()

        for (attempt in 1..3) {
            Log.i(tag, "Timer $scheduleId attempt $attempt/3 -> $mac")
            if (ble.sendPacketsBlocking(mac, packets, timeoutSeconds = 12L)) {
                Log.i(tag, "Timer $scheduleId succeeded!")
                return
            }
            Thread.sleep(2_000L)
        }
        Log.e(tag, "Timer $scheduleId failed after 3 attempts")
    }

    private fun startAsForeground(text: String) {
        val channelId = "govee_timer_channel"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "Bulb Timers", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Govee BLE")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(1001, notification)
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}
