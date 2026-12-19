package ru.sadok.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Локальные уведомления-напоминания о делах в саду (канал «sadok_reminders»).
 * Идентификаторы уведомлений стабильны для ключа задачи и различаются по этапу.
 */
object ReminderNotifier {
    const val CHANNEL_ID = "sadok_reminders"
    const val CHANNEL_NAME = "Напоминания о саде"
    const val CHANNEL_DESC = "Полив, обработки и другие дела в саду"
    const val ACTION_DONE = "ru.sadok.app.REMINDER_DONE"
    const val EXTRA_KEY = "reminder_key"
    const val EXTRA_STAGE = "reminder_stage"
    const val EXTRA_OPEN_TODAY = "ru.sadok.app.EXTRA_OPEN_TODAY"

    private const val BASE_ID = 4100
    private const val BODY_MAX = 120
    private val HHMM = DateTimeFormatter.ofPattern("HH:mm")

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH)
            channel.description = CHANNEL_DESC
            channel.setShowBadge(true)
            nm.createNotificationChannel(channel)
        }
    }

    /** Разрешены ли уведомления приложения (POST_NOTIFICATIONS на 33+, общий переключатель на 24+). */
    fun notificationsAllowed(context: Context): Boolean {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                val granted = context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            nm.areNotificationsEnabled()
        } catch (e: Exception) {
            false
        }
    }

    /** Базовый id для ключа: 4100 + (hash & 0x7fffffff) % 5000 (не пересекается с 1001 сервиса). */
    fun baseId(key: String): Int = BASE_ID + ((key.hashCode() and 0x7fffffff) % 5000)

    fun idFor(key: String, stage: ReminderStage): Int = when (stage) {
        ReminderStage.FIRST -> baseId(key)
        ReminderStage.HOUR -> baseId(key) + 5000
        ReminderStage.OVERDUE -> baseId(key) + 10000
    }

    private fun kindEmoji(kind: String): String = when (kind) {
        "watering" -> "💧"
        "treatment" -> "🦠"
        "feeding" -> "🌿"
        "pruning" -> "✂️"
        "cover" -> "❄️"
        else -> "🌱"
    }

    private fun shorten(text: String, max: Int): String {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        return if (clean.length <= max) clean else clean.take(max - 1).trimEnd() + "…"
    }

    private fun startsWithSymbolic(text: String): Boolean {
        val first = text.trim().firstOrNull() ?: return false
        return first.isSurrogate() || first.code >= 0x2000
    }

    private fun hhmm(task: ReminderTask, tzName: String?): String {
        val zone = try {
            TimeUtil.zoneOf(tzName)
        } catch (e: Exception) {
            ZoneId.systemDefault()
        }
        return HHMM.format(task.deadlineAt.atZone(zone))
    }

    fun titleFor(task: ReminderTask, stage: ReminderStage): String {
        val title = task.title.trim().ifEmpty { ReminderRules.kindLabel(task.kind) }
        return when (stage) {
            ReminderStage.FIRST -> if (startsWithSymbolic(title)) title else "${kindEmoji(task.kind)} $title"
            ReminderStage.HOUR -> "⏰ Через час дедлайн: $title"
            ReminderStage.OVERDUE -> "⏰ Срок истекает: $title"
        }
    }

    fun bodyFor(task: ReminderTask, stage: ReminderStage, tzName: String?): String {
        val title = task.title.trim().ifEmpty { ReminderRules.kindLabel(task.kind) }
        val due = hhmm(task, tzName)
        return when (stage) {
            ReminderStage.FIRST -> {
                val short = shorten(task.body, BODY_MAX)
                if (short.isEmpty()) "Срок — до $due" else "$short\nСрок — до $due"
            }
            ReminderStage.HOUR -> "Остался 1 час, чтобы выполнить или отметить: $title. Срок — до $due."
            ReminderStage.OVERDUE -> "Время выполнения подходит к концу. Выполните или отметьте: $title."
        }
    }

    /**
     * Показывает уведомление. Возвращает true, только если оно реально отправлено
     * (при запрете уведомлений — false, чтобы движок не выставлял флаги этапов).
     */
    fun post(context: Context, task: ReminderTask, stage: ReminderStage, tzName: String? = null): Boolean {
        if (!notificationsAllowed(context)) return false
        return try {
            ensureChannel(context)
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            val id = idFor(task.key, stage)

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_TODAY, true)
            }
            val contentPi = PendingIntent.getActivity(
                context, id, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val doneIntent = Intent(context, ReminderReceiver::class.java).apply {
                action = ACTION_DONE
                putExtra(EXTRA_KEY, task.key)
                putExtra(EXTRA_STAGE, stage.name.lowercase())
            }
            val donePi = PendingIntent.getBroadcast(
                context, id, doneIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_sadok)
                .setContentTitle(titleFor(task, stage))
                .setContentText(shorten(task.title.trim().ifEmpty { ReminderRules.kindLabel(task.kind) }, BODY_MAX))
                .setStyle(Notification.BigTextStyle().bigText(bodyFor(task, stage, tzName)))
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setContentIntent(contentPi)
                .addAction(
                    Notification.Action.Builder(
                        null, "✓ Выполнено", donePi,
                    ).build(),
                )
                .build()
            nm.notify(id, notification)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Снимает все уведомления (все этапы) для ключа задачи. */
    fun cancel(context: Context, key: String) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.cancel(baseId(key))
            nm.cancel(baseId(key) + 5000)
            nm.cancel(baseId(key) + 10000)
        } catch (e: Exception) {
            // ignore
        }
    }
}
