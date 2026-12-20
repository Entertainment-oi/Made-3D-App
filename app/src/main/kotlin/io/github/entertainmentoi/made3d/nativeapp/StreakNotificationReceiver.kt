package io.github.entertainmentoi.made3d.nativeapp

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import org.json.JSONObject

@Suppress("DEPRECATION")
class StreakNotificationReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            rescheduleAllFromPrefs(context)
            return
        }

        val kind = intent.getStringExtra(EXTRA_KIND) ?: KIND_STREAK
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "¡Tu mascota te espera!"
        val body = intent.getStringExtra(EXTRA_BODY) ?: "Entra y acaricia a tu mascota antes de que pasen 24h para no perder tu racha."
        val tag = intent.getStringExtra(EXTRA_TAG) ?: if (kind == KIND_EGG) "made3d-egg-ready" else "made3d-streak"
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, NOTIFICATION_ID)
        val channelId = if (kind == KIND_EGG) CHANNEL_EGGS_ID else CHANNEL_ID

        if (kind == KIND_EGG) {
            intent.getStringExtra(EXTRA_EGG_UID)?.let { removeSavedEgg(context, it) }
        } else {
            clearSavedStreak(context)
        }

        showNow(context, title, body, tag, notifId, channelId)
    }

    companion object {
        const val ACTION_SHOW = "io.github.entertainmentoi.made3d.nativeapp.ACTION_SHOW_NOTIFICATION"
        const val CHANNEL_ID = "made3d_streak_reminders"
        const val CHANNEL_EGGS_ID = "made3d_egg_reminders"
        const val NOTIFICATION_ID = 2025
        const val REQ_ALARM = 2026
        const val REQ_OPEN_APP = 2027
        const val EGG_REQ_BASE = 4000

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_BODY = "extra_body"
        const val EXTRA_TAG = "extra_tag"
        const val EXTRA_NOTIF_ID = "extra_notif_id"
        const val EXTRA_KIND = "extra_kind"
        const val EXTRA_EGG_UID = "extra_egg_uid"

        private const val KIND_STREAK = "streak"
        private const val KIND_EGG = "egg"
        private const val PREFS = "made3d_streak_notifs"
        private const val KEY_STREAK = "pending_streak"
        private const val KEY_EGGS = "pending_eggs"

        fun canPostNotifications(context: Context): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        }

        fun ensureChannel(context: Context): NotificationManager? = ensureChannels(context)

        fun ensureChannels(context: Context): NotificationManager? {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val streakChannel = NotificationChannel(
                    CHANNEL_ID,
                    "Recordatorios de Racha",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Avisos diarios para cuidar a tu mascota y no perder tu racha."
                }
                val eggChannel = NotificationChannel(
                    CHANNEL_EGGS_ID,
                    "Huevos e Incubadora",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Avisos cuando tus huevos estén listos para eclosionar."
                }
                manager.createNotificationChannel(streakChannel)
                manager.createNotificationChannel(eggChannel)
            }
            return manager
        }

        fun showNow(
            context: Context,
            title: String,
            body: String,
            tag: String = "made3d-streak",
            notifId: Int = NOTIFICATION_ID,
            channelId: String = if (tag.contains("egg", ignoreCase = true)) CHANNEL_EGGS_ID else CHANNEL_ID
        ) {
            val manager = ensureChannels(context) ?: return
            if (!canPostNotifications(context)) return

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentPending = PendingIntent.getActivity(
                context,
                REQ_OPEN_APP,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, channelId)
            } else {
                Notification.Builder(context).setPriority(Notification.PRIORITY_HIGH)
            }

            val notification = builder
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(contentPending)
                .build()

            manager.notify(tag, notifId, notification)
        }

        private fun eggRequestCode(uid: String): Int = EGG_REQ_BASE + (uid.hashCode() and 0x0FFF)

        private fun scheduleAlarm(context: Context, triggerAt: Long, requestCode: Int, intent: Intent) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pending = PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
                }
            } catch (e: SecurityException) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } catch (e: Exception) {
                Log.e(Config.TAG, "scheduleAlarm: ${e.message}")
            }
        }

        fun scheduleStreak(context: Context, delayMs: Long, title: String, body: String) {
            ensureChannels(context)
            val triggerAt = System.currentTimeMillis() + delayMs.coerceAtLeast(60_000L)
            val intent = Intent(context, StreakNotificationReceiver::class.java).apply {
                action = ACTION_SHOW
                putExtra(EXTRA_KIND, KIND_STREAK)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_BODY, body)
                putExtra(EXTRA_TAG, "made3d-streak-reminder")
                putExtra(EXTRA_NOTIF_ID, NOTIFICATION_ID)
            }
            scheduleAlarm(context, triggerAt, REQ_ALARM, intent)
            val data = JSONObject()
                .put("triggerAt", triggerAt)
                .put("title", title)
                .put("body", body)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_STREAK, data.toString())
                .apply()
        }

        fun cancelStreak(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            if (alarmManager != null) {
                val intent = Intent(context, StreakNotificationReceiver::class.java).apply {
                    action = ACTION_SHOW
                }
                val pending = PendingIntent.getBroadcast(
                    context,
                    REQ_ALARM,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                alarmManager.cancel(pending)
            }
            clearSavedStreak(context)
        }

        fun scheduleEgg(context: Context, uid: String, delayMs: Long, title: String, body: String) {
            ensureChannels(context)
            val reqCode = eggRequestCode(uid)
            val triggerAt = System.currentTimeMillis() + delayMs.coerceAtLeast(1_000L)
            val intent = Intent(context, StreakNotificationReceiver::class.java).apply {
                action = ACTION_SHOW
                putExtra(EXTRA_KIND, KIND_EGG)
                putExtra(EXTRA_EGG_UID, uid)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_BODY, body)
                putExtra(EXTRA_TAG, "made3d-egg-$uid")
                putExtra(EXTRA_NOTIF_ID, reqCode)
            }
            scheduleAlarm(context, triggerAt, reqCode, intent)

            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val eggs = readEggsJson(prefs.getString(KEY_EGGS, null))
            eggs.put(
                uid,
                JSONObject()
                    .put("triggerAt", triggerAt)
                    .put("title", title)
                    .put("body", body)
            )
            prefs.edit().putString(KEY_EGGS, eggs.toString()).apply()
        }

        fun cancelAllEggs(context: Context) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val eggs = readEggsJson(prefs.getString(KEY_EGGS, null))
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            if (alarmManager != null) {
                val keys = eggs.keys()
                while (keys.hasNext()) {
                    val uid = keys.next()
                    val intent = Intent(context, StreakNotificationReceiver::class.java).apply {
                        action = ACTION_SHOW
                    }
                    val pending = PendingIntent.getBroadcast(
                        context,
                        eggRequestCode(uid),
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    alarmManager.cancel(pending)
                }
            }
            prefs.edit().remove(KEY_EGGS).apply()
        }

        fun rescheduleAllFromPrefs(context: Context) {
            val now = System.currentTimeMillis()
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            prefs.getString(KEY_STREAK, null)?.let { raw ->
                try {
                    val obj = JSONObject(raw)
                    val remaining = obj.optLong("triggerAt", 0L) - now
                    if (remaining > 0L) {
                        scheduleStreak(
                            context,
                            remaining,
                            obj.optString("title", "¡Tu mascota te espera!"),
                            obj.optString("body", "Entra y acaricia a tu mascota para no perder tu racha.")
                        )
                    } else {
                        clearSavedStreak(context)
                    }
                } catch (_: Exception) {
                    clearSavedStreak(context)
                }
            }

            val eggs = readEggsJson(prefs.getString(KEY_EGGS, null))
            val keys = ArrayList<String>()
            val it = eggs.keys()
            while (it.hasNext()) keys.add(it.next())
            for (uid in keys) {
                val obj = eggs.optJSONObject(uid) ?: continue
                val title = obj.optString("title", "¡Huevo listo para eclosionar!")
                val body = obj.optString("body", "Abre la incubadora de Racha en Made3D.")
                val remaining = obj.optLong("triggerAt", 0L) - now
                if (remaining > 0L) {
                    scheduleEgg(context, uid, remaining, title, body)
                } else {
                    removeSavedEgg(context, uid)
                    showNow(context, title, body, "made3d-egg-$uid", eggRequestCode(uid), CHANNEL_EGGS_ID)
                }
            }
        }

        private fun readEggsJson(raw: String?): JSONObject {
            if (raw.isNullOrBlank()) return JSONObject()
            return try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
        }

        private fun clearSavedStreak(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_STREAK).apply()
        }

        private fun removeSavedEgg(context: Context, uid: String) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val eggs = readEggsJson(prefs.getString(KEY_EGGS, null))
            eggs.remove(uid)
            prefs.edit().putString(KEY_EGGS, eggs.toString()).apply()
        }
    }
}