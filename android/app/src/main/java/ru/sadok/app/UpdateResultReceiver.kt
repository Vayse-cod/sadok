package ru.sadok.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Принимает результат установки APK из PackageInstaller (подтверждение пользователя, успех, ошибка). */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val app = context?.applicationContext as? SadokApp ?: return
        app.engine.updateManager.onInstallResult(intent)
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "ru.sadok.app.INSTALL_RESULT"
    }
}
