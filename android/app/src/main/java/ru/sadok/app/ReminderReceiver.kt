package ru.sadok.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Приёмник кнопки «✓ Выполнено» в уведомлении-напоминании.
 * Отмечает задачу выполненной (с записью в care_log) и снимает уведомления. Идемпотентен.
 */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ReminderNotifier.ACTION_DONE) return
        val key = intent.getStringExtra(ReminderNotifier.EXTRA_KEY) ?: return
        val app = context.applicationContext as? SadokApp ?: return
        val engine = app.engine
        val pending = goAsync()
        Thread({
            try {
                engine.completeReminder(key)
            } catch (e: Exception) {
                Log.w("SadokReminder", "Не удалось отметить напоминание: ${e.message}")
            } finally {
                try {
                    pending.finish()
                } catch (e: Exception) {
                    // ignore
                }
            }
        }, "sadok-reminder-done").start()
    }
}
