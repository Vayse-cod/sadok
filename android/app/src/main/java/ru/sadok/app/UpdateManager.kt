package ru.sadok.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Автообновления через GitHub Releases.
 * Проверяет последний релиз в репозитории BuildConfig.UPDATE_REPO, скачивает APK,
 * проверяет контрольную сумму (digest из GitHub), имя пакета, версию и подпись,
 * затем запускает системную установку через PackageInstaller.
 */
class UpdateManager(private val engine: Engine) {
    data class State(
        val state: String = "idle",            // idle|checking|up_to_date|available|downloading|ready|need_permission|installing|installed|error
        val available: Boolean = false,
        val latestVersion: String? = null,
        val latestTag: String? = null,
        val releaseName: String? = null,
        val notes: String? = null,
        val publishedAt: String? = null,
        val apkName: String? = null,
        val apkSize: Long? = null,
        val downloadUrl: String? = null,
        val digest: String? = null,
        val progress: Int = 0,
        val error: String? = null,
        val lastCheckedAt: String? = null,
    )

    private val context: Context get() = engine.context
    private val prefs = context.getSharedPreferences("sadok_update", Context.MODE_PRIVATE)
    private val stateLock = Any()

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val downloadClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    var state: State = State()
        private set

    val repo: String get() = BuildConfig.UPDATE_REPO

    private val updateDir: File get() = File(context.filesDir, "updates")
    private val apkFile: File get() = File(updateDir, "update.apk")

    init {
        restore()
    }

    private fun currentTriple(): List<Int> = versionTriple(BuildConfig.VERSION_NAME) ?: listOf(0, 0, 0)

    private fun versionTriple(v: String): List<Int>? {
        val m = Regex("(\\d+)\\.(\\d+)(?:\\.(\\d+))?").find(v.trim()) ?: return null
        val patch = m.groupValues.getOrNull(3)?.takeIf { it.isNotEmpty() } ?: "0"
        return listOf(m.groupValues[1].toInt(), m.groupValues[2].toInt(), patch.toInt())
    }

    private fun tripleLess(a: List<Int>, b: List<Int>): Boolean {
        for (i in 0..2) {
            if (a[i] != b[i]) return a[i] < b[i]
        }
        return false
    }

    private fun isNewer(remote: String, current: String): Boolean {
        val r = versionTriple(remote) ?: return false
        val c = versionTriple(current) ?: return false
        for (i in 0..2) {
            if (r[i] != c[i]) return r[i] > c[i]
        }
        // Одинаковые числа: версия с суффиксом (например, 1.2.0-test) считается новее, если текущая без суффикса.
        val rSuffix = remote.contains("-")
        val cSuffix = current.contains("-")
        return rSuffix && !cSuffix
    }

    /** Восстанавливает кэш состояния после перезапуска приложения/обновления. */
    private fun restore() = synchronized(stateLock) {
        val raw = prefs.getString("cached_state", null)
        var restored = try {
            if (raw != null) engine.gson.fromJson(raw, State::class.java) else State()
        } catch (e: Exception) {
            State()
        }
        if (restored == null) restored = State()
        val cur = currentTriple()
        val latest = restored.latestVersion?.let { versionTriple(it) }
        var st = restored
        synchronized(stateLock) {
            when (restored.state) {
                "checking", "downloading", "installing", "installed", "need_permission" -> {
                    st = when {
                        restored.available && latest != null && tripleLess(cur, latest) -> {
                            if (apkFile.exists()) restored.copy(state = "ready", progress = 100) else restored.copy(state = "available", progress = 0)
                        }
                        latest != null && !tripleLess(cur, latest) -> restored.copy(state = "up_to_date", available = false, error = null)
                        else -> restored.copy(state = if (restored.available) "available" else "idle", progress = 0)
                    }
                }
                "error" -> if (restored.available && latest != null && tripleLess(cur, latest) && apkFile.exists()) {
                    st = restored.copy(state = "ready", progress = 100, error = null)
                }
            }
        }
        state = st
    }

    private fun setState(persist: Boolean = false, transform: (State) -> State): State = synchronized(stateLock) {
        val next = transform(state)
        state = next
        if (persist) {
            try {
                prefs.edit().putString("cached_state", engine.gson.toJson(next)).apply()
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось сохранить состояние обновления: ${e.message}")
            }
        }
        next
    }

    private fun statusJson(stateOverride: State? = null): JsonObject {
        val s = stateOverride ?: state
        val o = engine.gson.toJsonTree(s).asJsonObject
        o.addProperty("current_version", BuildConfig.VERSION_NAME)
        o.addProperty("current_code", BuildConfig.VERSION_CODE)
        o.addProperty("repo", repo)
        val canInstall = try {
            context.packageManager.canRequestPackageInstalls()
        } catch (e: Exception) {
            true
        }
        o.addProperty("can_install", canInstall)
        val lastMs = prefs.getLong("last_check_ms", 0L)
        if (s.lastCheckedAt == null && lastMs > 0) o.addProperty("last_checked_at", TimeUtil.iso(Instant.ofEpochMilli(lastMs)))
        o.addProperty("downloaded", apkFile.exists())
        return o
    }

    fun currentStatusJson(): JsonObject = statusJson()

    // =========================================================================
    //  Проверка обновлений
    // =========================================================================

    /** Фоновая автопроверка (не чаще раза в 12 часов). Вызывается из сервиса. */
    fun autoCheck() {
        try {
            checkForUpdate(force = false)
        } catch (e: Exception) {
            Log.w(TAG, "Автопроверка обновлений: ${e.message}")
        }
    }

    @Volatile
    private var launchCheckedAtMs: Long = 0L

    /**
     * Проверка обновлений при запуске приложения (как в основном приложении автора):
     * не чаще раза в 5 минут на процесс; если сервис только что проверял GitHub — используем его результат.
     * При наличии новой версии MainActivity показывает диалог «Доступно обновление …».
     */
    fun checkOnLaunch(): State {
        val now = System.currentTimeMillis()
        if (now - launchCheckedAtMs < 5 * 60 * 1000L) return state
        launchCheckedAtMs = now
        val last = prefs.getLong("last_check_ms", 0L)
        if (last > 0 && now - last < 60 * 1000L) return state
        return try {
            checkForUpdate(force = true)
            state
        } catch (e: Exception) {
            Log.w(TAG, "Проверка обновлений при запуске: ${e.message}")
            state
        }
    }

    /** Разрешена ли установка обновлений из этого приложения (настройки Android). */
    fun canInstallPackages(): Boolean = try {
        context.packageManager.canRequestPackageInstalls()
    } catch (e: Exception) {
        true
    }

    /** Открыть системный экран «Установка неизвестных приложений» для «Садка». */
    fun requestInstallPermission() {
        setState(persist = true) { it.copy(state = "need_permission", error = null) }
        launchPermissionSettings()
    }

    fun checkForUpdate(force: Boolean = true): JsonObject {
        val now = Instant.now()
        val lastMs = prefs.getLong("last_check_ms", 0L)
        val intervalMs = 12 * 3600 * 1000L
        if (!force && lastMs > 0 && now.toEpochMilli() - lastMs < intervalMs) {
            return statusJson()
        }
        val prev = setState { it.copy(state = "checking", error = null) }
        val repoName = repo
        if (repoName.isBlank() || !repoName.contains("/")) {
            setState(persist = true) { it.copy(state = "error", error = "Не указан репозиторий обновлений") }
            return statusJson()
        }
        try {
            val request = Request.Builder()
                .url("https://api.github.com/repos/$repoName/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "SadokAndroid/${BuildConfig.VERSION_NAME}")
                .build()
            apiClient.newCall(request).execute().use { resp ->
                val bodyText = resp.body?.string().orEmpty()
                if (resp.code == 404) {
                    // Релизов ещё нет — считаем, что установлена актуальная версия.
                    prefs.edit().putLong("last_check_ms", now.toEpochMilli()).apply()
                    val st = setState(persist = true) {
                        it.copy(
                            state = "up_to_date", available = false, latestVersion = BuildConfig.VERSION_NAME,
                            error = null, lastCheckedAt = TimeUtil.iso(now),
                        )
                    }
                    return statusJson(st)
                }
                if (!resp.isSuccessful) {
                    val ghMsg = try {
                        JsonParser.parseString(bodyText).asJsonObject.str("message")
                    } catch (e: Exception) {
                        null
                    }
                    throw RuntimeException("GitHub ответил HTTP ${resp.code}" + if (!ghMsg.isNullOrBlank()) ": $ghMsg" else "")
                }
                val json = JsonParser.parseString(bodyText).asJsonObject
                val tag = json.str("tag_name") ?: ""
                // Нормализация как в PhotoAlbum (AppVersion.normalize): v1.2 → 1.2, v1.2-test → 1.2-test.
                // Сравнение версий при этом идёт по числовым частям (versionTriple + суффикс).
                val version = tag.trim().removePrefix("v").removePrefix("V").ifBlank {
                    versionTriple(tag)?.joinToString(".") ?: ""
                }
                val assets = json.arr("assets")?.filter { it.isJsonObject }?.map { it.asJsonObject } ?: emptyList()
                val apkAssets = assets.filter { (it.str("name") ?: "").endsWith(".apk", ignoreCase = true) }
                val asset = apkAssets.firstOrNull { (it.str("name") ?: "").contains(version) } ?: apkAssets.firstOrNull()
                val newer = isNewer(version, BuildConfig.VERSION_NAME) && asset != null
                val versionChanged = prev.latestVersion != null && prev.latestVersion != version
                if (versionChanged) {
                    apkFile.delete()
                    prefs.edit().remove("notified_available").remove("notified_ready").apply()
                }
                val nextState = when {
                    newer -> {
                        val ready = apkFile.exists() && prev.latestVersion == version && prev.state in setOf("ready", "installing", "need_permission")
                        if (ready) "ready" else "available"
                    }
                    else -> "up_to_date"
                }
                prefs.edit().putLong("last_check_ms", now.toEpochMilli()).apply()
                val st = setState(persist = true) {
                    it.copy(
                        state = nextState, available = newer,
                        latestVersion = version, latestTag = tag,
                        releaseName = json.str("name") ?: tag,
                        notes = json.str("body") ?: "",
                        publishedAt = json.str("published_at"),
                        apkName = asset?.str("name"), apkSize = asset?.dbl("size")?.toLong(),
                        downloadUrl = asset?.str("browser_download_url"), digest = asset?.str("digest"),
                        progress = if (nextState == "ready") 100 else 0,
                        error = null, lastCheckedAt = TimeUtil.iso(now),
                    )
                }
                if (newer && nextState == "available") notifyAvailableOnce(version)
                return statusJson(st)
            }
        } catch (e: Exception) {
            val message = when (e) {
                is java.net.UnknownHostException -> "Нет связи с GitHub. Проверьте интернет и повторите проверку."
                is java.net.SocketTimeoutException -> "GitHub не ответил вовремя. Попробуйте позже."
                else -> e.message ?: "Не удалось проверить обновления"
            }
            setState(persist = true) { it.copy(state = "error", error = message) }
            return statusJson()
        }
    }

    // =========================================================================
    //  Скачивание
    // =========================================================================

    fun downloadUpdate(): JsonObject {
        val cur = synchronized(stateLock) { state }
        if (cur.state == "downloading") return statusJson()
        if (cur.state == "ready" && apkFile.exists()) return statusJson()
        val url = cur.downloadUrl
        if (!cur.available || url.isNullOrBlank()) {
            setState { it.copy(state = "error", error = "Сначала проверьте обновления — доступных релизов нет") }
            return statusJson()
        }
        val expectedVersion = cur.latestVersion
        setState(persist = false) { it.copy(state = "downloading", progress = 0, error = null) }
        Thread({
            val tmp = File(updateDir, "update.apk.part")
            try {
                updateDir.mkdirs()
                if (tmp.exists()) tmp.delete()
                val request = Request.Builder().url(url).header("User-Agent", "SadokAndroid/${BuildConfig.VERSION_NAME}").build()
                downloadClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) throw RuntimeException("Сервер обновлений ответил HTTP ${resp.code}")
                    val body = resp.body ?: throw RuntimeException("Пустой ответ сервера обновлений")
                    val total = body.contentLength().takeIf { it > 0 } ?: (cur.apkSize ?: -1L)
                    var readTotal = 0L
                    var lastPct = -1
                    body.byteStream().use { ins ->
                        tmp.outputStream().use { os ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n <= 0) break
                                os.write(buf, 0, n)
                                readTotal += n
                                if (total > 0) {
                                    val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        setState { s -> if (s.state == "downloading") s.copy(progress = pct) else s }
                                    }
                                }
                            }
                            os.flush()
                        }
                    }
                }
                if (tmp.length() <= 0L) throw RuntimeException("Скачанный файл пуст")
                // 1. Контрольная сумма из GitHub (digest: "sha256:..."), если она опубликована.
                val digest = cur.digest?.trim()?.lowercase()
                if (!digest.isNullOrEmpty() && digest.startsWith("sha256:")) {
                    val actual = "sha256:" + sha256File(tmp)
                    if (!actual.equals(digest, true)) throw RuntimeException("Контрольная сумма APK не совпадает — скачивание повреждено или подменено")
                }
                // 2. Это действительно APK «Садка» и версия новее установленной.
                @Suppress("DEPRECATION")
                val archive = context.packageManager.getPackageArchiveInfo(
                    tmp.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
                ) ?: throw RuntimeException("Скачанный файл не является корректным APK")
                if (archive.packageName != context.packageName) throw RuntimeException("APK относится к другому приложению (${archive.packageName})")
                val newCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
                if (newCode <= BuildConfig.VERSION_CODE.toLong()) throw RuntimeException("В релизе версия не новее установленной (код $newCode ≤ ${BuildConfig.VERSION_CODE})")
                // 3. Подпись должна совпадать с подписью установленного приложения.
                if (!sameSigner(archive)) throw RuntimeException("APK подписан другим ключом и не может обновить приложение")
                // 4. Атомарно заменяем итоговый файл.
                if (apkFile.exists()) apkFile.delete()
                if (!tmp.renameTo(apkFile)) {
                    tmp.copyTo(apkFile, overwrite = true)
                    tmp.delete()
                }
                val st = setState(persist = true) { it.copy(state = "ready", progress = 100, error = null, latestVersion = expectedVersion ?: it.latestVersion) }
                notifyReadyOnce(st.latestVersion ?: "")
            } catch (e: Exception) {
                try {
                    if (tmp.exists()) tmp.delete()
                } catch (ignored: Exception) {
                }
                val msg = when (e) {
                    is java.net.UnknownHostException -> "Нет связи с GitHub — не удалось скачать обновление"
                    is java.net.SocketTimeoutException -> "Слишком медленное соединение — скачивание прервано"
                    else -> e.message ?: "Не удалось скачать обновление"
                }
                setState(persist = true) { it.copy(state = "error", progress = 0, error = msg) }
            }
        }, "sadok-update-download").start()
        return statusJson()
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun certDigest(bytes: ByteArray?): String? {
        if (bytes == null) return null
        return try {
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun sameSigner(archive: android.content.pm.PackageInfo): Boolean {
        return try {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            val current = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES)
            val currentDigest: String?
            val archiveDigest: String?
            if (Build.VERSION.SDK_INT >= 28) {
                currentDigest = certDigest(current.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray())
                archiveDigest = certDigest(archive.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray())
            } else {
                @Suppress("DEPRECATION")
                currentDigest = certDigest(current.signatures?.firstOrNull()?.toByteArray())
                @Suppress("DEPRECATION")
                archiveDigest = certDigest(archive.signatures?.firstOrNull()?.toByteArray())
            }
            currentDigest != null && archiveDigest != null && currentDigest == archiveDigest
        } catch (e: Exception) {
            Log.w(TAG, "Проверка подписи: ${e.message}")
            false
        }
    }

    // =========================================================================
    //  Установка через PackageInstaller
    // =========================================================================

    private fun launchPermissionSettings() {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось открыть настройки разрешения установки: ${e.message}")
        }
    }

    fun installUpdate(): JsonObject {
        val cur = synchronized(stateLock) { state }
        if (cur.state == "downloading") return statusJson()
        if (!apkFile.exists()) {
            setState(persist = true) { it.copy(state = "error", error = "Файл обновления не найден — скачайте обновление заново") }
            return statusJson()
        }
        val canInstall = try {
            context.packageManager.canRequestPackageInstalls()
        } catch (e: Exception) {
            true
        }
        if (!canInstall) {
            // Открываем системный экран «Установка неизвестных приложений» для «Садка».
            setState(persist = true) { it.copy(state = "need_permission", error = null) }
            launchPermissionSettings()
            return statusJson()
        }
        return try {
            val pm = context.packageManager
            val installer = pm.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(context.packageName)
            params.setSize(apkFile.length())
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apkFile.length()).use { out ->
                    apkFile.inputStream().use { ins -> ins.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(context, UpdateResultReceiver::class.java).setAction(UpdateResultReceiver.ACTION_INSTALL_RESULT)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pending.intentSender)
            }
            setState(persist = true) { it.copy(state = "installing", error = null) }
            statusJson()
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка запуска установки", e)
            setState(persist = true) { it.copy(state = "error", error = "Не удалось запустить установку: ${e.message}") }
            statusJson()
        }
    }

    /** Результат установки из PackageInstaller (вызывается из UpdateResultReceiver). */
    fun onInstallResult(intent: Intent?) {
        if (intent == null) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    try {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(confirm)
                    } catch (e: Exception) {
                        Log.w(TAG, "Не удалось открыть окно подтверждения установки: ${e.message}")
                        setState(persist = true) { it.copy(state = "error", error = "Не удалось открыть окно установки: ${e.message}") }
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                setState(persist = true) { it.copy(state = "installed", error = null) }
            }
            else -> {
                // Пользователь отменил установку или система отклонила пакет.
                setState(persist = true) {
                    it.copy(state = "error", error = "Установка не выполнена: " + (message ?: "отменено пользователем").take(200))
                }
            }
        }
    }

    // =========================================================================
    //  Уведомления
    // =========================================================================

    private fun notifyAvailableOnce(version: String) {
        val key = "notified_available"
        if (prefs.getString(key, null) == version) return
        prefs.edit().putString(key, version).apply()
        notify("Доступно обновление «Садок» $version", "Откройте приложение → Настройки → Обновления приложения")
    }

    private fun notifyReadyOnce(version: String) {
        val key = "notified_ready"
        if (prefs.getString(key, null) == version) return
        prefs.edit().putString(key, version).apply()
        notify("Обновление «Садок» $version скачано", "Нажмите, чтобы установить: Настройки → Обновления приложения")
    }

    private fun notify(title: String, text: String) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, "Обновления приложения", NotificationManager.IMPORTANCE_DEFAULT)
                ch.description = "Уведомления о новых версиях «Садка»"
                nm.createNotificationChannel(ch)
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(context, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_sadok)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_UPDATE_ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "Уведомление об обновлении: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SadokUpdate"
        const val CHANNEL_ID = "sadok_updates"
        const val NOTIF_UPDATE_ID = 1002
    }
}
