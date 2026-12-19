package ru.sadok.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Фоновый сервис «Садок»: держит встроенный HTTP-сервер для контроллеров ESP32 и планировщик автополива.
 * Пока сервис работает (постоянное уведомление в шторке), телефон отвечает контроллерам в Wi-Fi сети сада.
 */
class GardenService : Service() {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    @Volatile
    private var scheduled = false

    private val engine: Engine get() = (application as SadokApp).engine

    override fun onCreate() {
        super.onCreate()
        createChannel()
        try {
            ReminderNotifier.ensureChannel(this)
        } catch (e: Exception) {
            Log.w(TAG, "Канал напоминаний: ${e.message}")
        }
        val notification = buildNotification("Запуск сервера полива…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!scheduled) {
            scheduled = true
            executor.execute {
                try {
                    val ok = engine.startServer()
                    updateNotification(if (ok) null else (engine.serverError ?: "Сервер не запущен"))
                    try {
                        engine.tick()
                    } catch (e: Exception) {
                        Log.w(TAG, "Первый такт планировщика: ${e.message}")
                    }
                    executor.scheduleWithFixedDelay(
                        {
                            try {
                                engine.tick()
                                updateNotification(null)
                            } catch (e: Exception) {
                                Log.w(TAG, "Такт планировщика: ${e.message}")
                            }
                        },
                        30, 30, TimeUnit.SECONDS,
                    )
                    // Фоновая проверка обновлений (не чаще раза в 12 часов, не блокирует планировщик).
                    try {
                        engine.updateManager.autoCheck()
                    } catch (e: Exception) {
                        Log.w(TAG, "Автопроверка обновлений: ${e.message}")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Ошибка запуска сервиса", e)
                }
            }
        }
        return START_STICKY
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
            channel.description = getString(R.string.channel_desc)
            channel.setShowBadge(false)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sadok)
            .setContentTitle("Садок следит за садом")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(text: String?) {
        val manager = getSystemService(NotificationManager::class.java)
        val ip = NetworkUtil.wifiIp()
        val msg = when {
            text != null -> text
            engine.serverRunning && ip != null -> {
                val zones = engine.store.listZones().size
                val devices = engine.store.listDevices().size
                "Сервер: http://$ip:${engine.serverPort} · зон: $zones · контроллеров: $devices"
            }
            engine.serverRunning -> "Сервер работает на порту ${engine.serverPort}. Подключите телефон к Wi-Fi сети сада"
            else -> engine.serverError ?: "Сервер полива не запущен"
        }
        try {
            manager.notify(NOTIF_ID, buildNotification(msg))
        } catch (e: Exception) {
            // SecurityException при запрете уведомлений не должен ронять сервис
        }
    }

    override fun onDestroy() {
        scheduled = false
        executor.shutdownNow()
        engine.stopServer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "SadokService"
        const val CHANNEL_ID = "sadok_server"
        const val NOTIF_ID = 1001
    }
}
