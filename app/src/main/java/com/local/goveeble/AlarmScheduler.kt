package com.local.goveeble

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

object AlarmScheduler {

    const val EXTRA_SCHEDULE_ID = "extra_schedule_id"

    fun scheduleAll(context: Context) {
        val store = ScheduleStore(context)
        val schedules = store.getSchedules()
        schedules.forEach { schedule ->
            if (schedule.enabled) {
                scheduleOne(context, schedule)
            } else {
                cancelOne(context, schedule.id)
            }
        }
    }

    fun scheduleOne(context: Context, schedule: BulbSchedule) {
        if (!schedule.enabled) {
            cancelOne(context, schedule.id)
            return
        }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = schedule.nextTriggerTimeMillis()
        val pi = pendingIntentFor(context, schedule.id)

        // setAlarmClock is the highest-priority exact alarm API on Android and bypasses Doze mode.
        val showIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, showIntent), pi)
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    fun cancelOne(context: Context, scheduleId: Int) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        alarmManager.cancel(pendingIntentFor(context, scheduleId))
    }

    private fun pendingIntentFor(context: Context, scheduleId: Int): PendingIntent {
        val intent = Intent(context, TimerReceiver::class.java).apply {
            putExtra(EXTRA_SCHEDULE_ID, scheduleId)
        }
        return PendingIntent.getBroadcast(
            context,
            scheduleId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
