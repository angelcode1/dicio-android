package org.stypox.dicio.skills.timer

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import java.util.UUID
import org.json.JSONObject
import org.stypox.dicio.MainActivity
import org.stypox.dicio.R

internal data class TimerRecord(
    val id: String,
    val name: String?,
    val startedAt: Long,
    val deadline: Long,
    val elapsedDeadline: Long,
    val boot: Int,
) {
    fun remaining(context: Context): Long =
        if (boot == bootCount(context)) elapsedDeadline - SystemClock.elapsedRealtime()
        else deadline - System.currentTimeMillis()
}

private fun bootCount(context: Context) =
    Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

internal object TimerAlarms {
    private fun prefs(context: Context) = context.getSharedPreferences("timers", Context.MODE_PRIVATE)
    private fun decode(id: String, value: String): TimerRecord {
        val json = JSONObject(value)
        return TimerRecord(id, if (json.isNull("name")) null else json.getString("name"),
            json.getLong("start"), json.getLong("wall"), json.getLong("elapsed"), json.getInt("boot"))
    }

    fun records(context: Context): List<TimerRecord> = prefs(context).all.map { (id, value) ->
        decode(id, value as String)
    }.sortedBy { it.startedAt }

    fun get(context: Context, id: String): TimerRecord? =
        prefs(context).getString(id, null)?.let { decode(id, it) }

    fun create(context: Context, duration: Long, name: String?): TimerRecord {
        val now = System.currentTimeMillis()
        val record = TimerRecord(UUID.randomUUID().toString(), name, now, Math.addExact(now, duration),
            Math.addExact(SystemClock.elapsedRealtime(), duration), bootCount(context))
        val json = JSONObject().put("name", name).put("start", now).put("wall", record.deadline)
            .put("elapsed", record.elapsedDeadline).put("boot", record.boot)
        check(prefs(context).edit().putString(record.id, json.toString()).commit())
        try {
            schedule(context, record)
        } catch (error: RuntimeException) {
            prefs(context).edit().remove(record.id).commit()
            throw error
        }
        return record
    }

    private fun operation(context: Context, id: String): PendingIntent {
        val intent = Intent(context, TimerAlarmReceiver::class.java)
            .setData(Uri.fromParts("dicio-timer", id, null))
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    fun schedule(context: Context, record: TimerRecord) {
        val alarms = context.getSystemService(AlarmManager::class.java)!!
        val time = SystemClock.elapsedRealtime() + record.remaining(context).coerceAtLeast(0)
        val operation = operation(context, record.id)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, time, operation)
                return
            } catch (_: SecurityException) {
                // Special access can be revoked between the check and the scheduling call.
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, time, operation)
    }

    fun remove(context: Context, id: String) {
        if (!prefs(context).contains(id)) return
        check(prefs(context).edit().remove(id).commit())
        context.getSystemService(AlarmManager::class.java)!!.cancel(operation(context, id))
    }
}

class TimerAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            TimerAlarms.records(context).forEach { TimerAlarms.schedule(context, it) }
            return
        }
        val id = intent.data?.schemeSpecificPart ?: return
        val record = TimerAlarms.get(context, id) ?: return
        if (TimerSkill.expireLiveTimer(id)) return
        val manager = context.getSystemService(NotificationManager::class.java)!!
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val channel = NotificationChannel("timer_expiry", context.getString(R.string.skill_name_timer),
            NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(sound, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        }
        manager.createNotificationChannel(channel)
        val title = formatStringWithName(context, record.name, R.string.skill_timer_expired,
            R.string.skill_timer_expired_name)
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        if (manager.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED)) {
            manager.notify(id, 1, Notification.Builder(context, channel.id)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle(title)
                .setCategory(Notification.CATEGORY_ALARM).setContentIntent(open)
                .setAutoCancel(true).build())
        } else {
            RingtoneManager.getRingtone(context, sound)?.play()
        }
        TimerAlarms.remove(context, id)
    }
}
