package ru.sadok.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

/**
 * Единственный экран приложения: WebView с локальным интерфейсом «Садка» (http://127.0.0.1:<port>/).
 * Вся логика и данные — в движке на телефоне; фоновый сервис держит сервер для ESP32.
 * При запуске приложение проверяет обновления на GitHub и при наличии новой версии показывает
 * диалог «Доступно обновление …» с кнопкой «Скачать и установить» (как в основном приложении автора).
 */
class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var root: FrameLayout
    private lateinit var engine: Engine
    private var errorOverlay: View? = null

    // ---------- выбор фото для агронома (камера / галерея из WebView) ----------
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraPhotoUri: Uri? = null

    private val uiHandler = Handler(Looper.getMainLooper())

    // ---------- диалог автообновления ----------
    private var updateDialog: AlertDialog? = null
    private var updateDialogVersion: String? = null
    private var dismissedUpdateVersion: String? = null
    private var dialogDownloading = false
    private var dialogProgressBar: ProgressBar? = null
    private var dialogStatusText: TextView? = null
    private var dialogPositiveButton: Button? = null
    private var dialogNegativeButton: Button? = null
    private var dialogPolling = false
    private var pendingOpenToday = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = (application as SadokApp).engine
        root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#F3F6EF"))

        webView = WebView(this)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = userAgentString + " SadokAndroid/1.0"
            mediaPlaybackRequiresUserGesture = true
        }
        webView.setBackgroundColor(Color.parseColor("#F3F6EF"))
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val req = request ?: return false
                val url = req.url
                val host = url.host ?: ""
                if (url.port == engine.serverPort && (host == "127.0.0.1" || host == "localhost")) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                } catch (e: Exception) {
                    Log.w(TAG, "Не удалось открыть ссылку: ${e.message}")
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                hideProgress()
                if (pendingOpenToday) openTodayTab()
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    showError("Не удалось открыть приложение: ${error?.description ?: "ошибка сети"}. Проверьте, что сервис «Садка» запущен.")
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                cameraPhotoUri = null
                if (filePathCallback == null) return false
                if (fileChooserParams?.isCaptureEnabled == true) {
                    launchCameraChooser()
                } else {
                    showPhotoSourceDialog()
                }
                return true
            }
        }
        root.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        progress = ProgressBar(this)
        root.addView(progress, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)

        pendingOpenToday = intent?.getBooleanExtra(ReminderNotifier.EXTRA_OPEN_TODAY, false) == true
        requestNotificationPermissionIfNeeded()
        startGardenService()
        launchWebUi()
        checkUpdatesOnLaunch()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(ReminderNotifier.EXTRA_OPEN_TODAY, false) == true) {
            pendingOpenToday = true
            openTodayTab()
        }
    }

    /** Переключает WebView на вкладку «Сегодня» (переход из уведомления-напоминания); безопасно при любой ошибке. */
    private fun openTodayTab() {
        if (!::webView.isInitialized) return
        pendingOpenToday = false
        try {
            webView.evaluateJavascript(
                "(function(){try{if(typeof window.showTab==='function'){window.showTab('today');}}catch(e){}})();",
                null,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось открыть вкладку «Сегодня»: ${e.message}")
        }
    }

    private fun startGardenService() {
        try {
            startForegroundService(Intent(this, GardenService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось запустить сервис: ${e.message}")
        }
    }

    private fun launchWebUi() {
        progress.visibility = View.VISIBLE
        Thread {
            val ok = engine.startServer()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (ok) {
                    webView.loadUrl("http://127.0.0.1:${engine.serverPort}/")
                } else {
                    showError(engine.serverError ?: "Не удалось запустить локальный сервер")
                }
            }
        }.start()
    }

    // =========================================================================
    //  Фото для агронома: <input type="file"> из WebView → камера или галерея
    // =========================================================================

    private fun showPhotoSourceDialog() {
        try {
            AlertDialog.Builder(this)
                .setTitle("Фото растения")
                .setItems(arrayOf("📷 Сделать фото", "🖼 Выбрать из галереи")) { _, which ->
                    if (which == 0) launchCameraChooser() else launchGalleryChooser()
                }
                .setNegativeButton("Отмена") { _, _ -> cancelFileChooser() }
                .setOnCancelListener { cancelFileChooser() }
                .show()
        } catch (e: Exception) {
            Log.w(TAG, "Диалог выбора фото: ${e.message}")
            cancelFileChooser()
        }
    }

    private fun cancelFileChooser() {
        val cb = filePathCallback
        filePathCallback = null
        cameraPhotoUri = null
        try {
            cb?.onReceiveValue(null)
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun launchCameraChooser() {
        try {
            val dir = File(cacheDir, "agro_camera").apply { mkdirs() }
            // Старые снимки из кэша удаляем, чтобы он не разрастался
            val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            dir.listFiles()?.forEach { f -> if (f.lastModified() < cutoff) f.delete() }
            val photo = File(dir, "photo_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", photo)
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = ClipData.newRawUri("photo", uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (intent.resolveActivity(packageManager) == null) {
                cameraPhotoUri = null
                Toast.makeText(this, "Камера не найдена — выберите фото из галереи", Toast.LENGTH_SHORT).show()
                launchGalleryChooser()
                return
            }
            cameraPhotoUri = uri
            startActivityForResult(intent, REQ_PICK_PHOTO)
        } catch (e: Exception) {
            Log.w(TAG, "Камера недоступна: ${e.message}")
            cameraPhotoUri = null
            Toast.makeText(this, "Не удалось открыть камеру", Toast.LENGTH_SHORT).show()
            launchGalleryChooser()
        }
    }

    private fun launchGalleryChooser() {
        try {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(intent, REQ_PICK_PHOTO)
        } catch (e: Exception) {
            Log.w(TAG, "Галерея недоступна: ${e.message}")
            Toast.makeText(this, "Не удалось открыть галерею", Toast.LENGTH_SHORT).show()
            cancelFileChooser()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_PICK_PHOTO) {
            val cb = filePathCallback
            filePathCallback = null
            val fromCamera = cameraPhotoUri
            cameraPhotoUri = null
            val uri: Uri? = when {
                resultCode != RESULT_OK -> null
                fromCamera != null -> fromCamera
                data?.data != null -> data.data
                else -> data?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }
            try {
                cb?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
            } catch (e: Exception) {
                Log.w(TAG, "Передача фото в WebView: ${e.message}")
            }
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    // =========================================================================
    //  Автообновление при запуске: проверка → диалог → загрузка → установка
    // =========================================================================

    private fun checkUpdatesOnLaunch() {
        Thread({
            val st = try {
                engine.updateManager.checkOnLaunch()
            } catch (e: Exception) {
                Log.w(TAG, "Проверка обновлений: ${e.message}")
                null
            }
            if (st != null && st.available && st.state == "available") {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) maybeShowUpdateDialog(st)
                }
            }
        }, "sadok-update-check").start()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun fmtSize(bytes: Long?): String {
        val b = bytes ?: 0L
        return if (b >= 1048576L) String.format(Locale.US, "%.1f МБ", b / 1048576.0) else "${(b + 1023) / 1024} КБ"
    }

    private fun maybeShowUpdateDialog(st: UpdateManager.State) {
        val version = st.latestVersion ?: return
        if (dismissedUpdateVersion == version) return
        val existing = updateDialog
        if (existing != null && existing.isShowing) return
        updateDialogVersion = version

        val pad = dp(20)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, dp(4))
        }
        val infoView = TextView(this).apply {
            text = "Установлена версия ${BuildConfig.VERSION_NAME}. Новый APK: ${fmtSize(st.apkSize)}."
            textSize = 15f
            setTextColor(Color.parseColor("#1E2A19"))
        }
        content.addView(infoView)

        val notesText = (st.notes ?: "").trim()
        if (notesText.isNotEmpty()) {
            val notesTitle = TextView(this).apply {
                text = "Что нового:"
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#1E2A19"))
                setPadding(0, dp(12), 0, dp(4))
            }
            content.addView(notesTitle)
            val notesView = TextView(this).apply {
                text = notesText
                textSize = 13f
                setTextColor(Color.parseColor("#4D5A48"))
                setLineSpacing(0f, 1.15f)
            }
            val scroll = ScrollView(this).apply {
                addView(notesView)
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { height = dp(190) }
            }
            content.addView(scroll)
        }

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        content.addView(progressBar)
        dialogProgressBar = progressBar

        val statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#4D5A48"))
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        content.addView(statusView)
        dialogStatusText = statusView

        val dialog = AlertDialog.Builder(this)
            .setTitle("Доступно обновление «Садок» $version")
            .setView(content)
            .setPositiveButton("Скачать и установить", null)
            .setNegativeButton("Позже", null)
            .create()
        updateDialog = dialog
        dialog.setOnShowListener {
            dialogPositiveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            dialogNegativeButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            dialogPositiveButton?.setOnClickListener { onUpdateDialogPrimaryClick() }
            dialogNegativeButton?.setOnClickListener { dismissUpdateDialog() }
        }
        dialog.setOnCancelListener { dismissUpdateDialog() }
        dialog.show()
    }

    private fun dismissUpdateDialog() {
        if (dialogDownloading) return
        dialogPolling = false
        uiHandler.removeCallbacksAndMessages(null)
        dismissedUpdateVersion = updateDialogVersion
        updateDialog?.dismiss()
        updateDialog = null
    }

    private fun onUpdateDialogPrimaryClick() {
        val upd = engine.updateManager
        val st = upd.state
        if (dialogDownloading) return
        // 1. Разрешение Android на установку обновлений для «Садка».
        if (!upd.canInstallPackages()) {
            Toast.makeText(this, "Разрешите установку обновлений для «Садка» в настройках и вернитесь в приложение", Toast.LENGTH_LONG).show()
            upd.requestInstallPermission()
            return
        }
        // 2. Файл уже скачан — запускаем системную установку.
        if (st.state == "ready") {
            startInstallFromDialog()
            return
        }
        if (!st.available) {
            Toast.makeText(this, "Обновление сейчас недоступно — попробуйте проверить позже", Toast.LENGTH_SHORT).show()
            return
        }
        // 3. Скачиваем APK с прогрессом в диалоге.
        dialogDownloading = true
        dialogPolling = true
        val version = st.latestVersion ?: ""
        dialogPositiveButton?.isEnabled = false
        dialogPositiveButton?.text = "Скачиваю…"
        dialogNegativeButton?.isEnabled = false
        updateDialog?.let { if (it.isShowing) it.setCancelable(false) }
        dialogProgressBar?.visibility = View.VISIBLE
        dialogProgressBar?.progress = 0
        dialogStatusText?.visibility = View.VISIBLE
        dialogStatusText?.text = "Скачивание… 0%"
        upd.downloadUpdate()
        pollDownloadProgress()
    }

    private fun pollDownloadProgress() {
        if (!dialogPolling) return
        val st = engine.updateManager.state
        when (st.state) {
            "downloading" -> {
                dialogProgressBar?.progress = st.progress
                dialogStatusText?.text = "Скачивание… ${st.progress}%"
                uiHandler.postDelayed({ pollDownloadProgress() }, 300)
            }
            "ready" -> {
                dialogDownloading = false
                dialogPolling = false
                dialogProgressBar?.progress = 100
                dialogStatusText?.text = "Проверено. Запускаем установку…"
                startInstallFromDialog()
            }
            "error" -> {
                dialogDownloading = false
                dialogPolling = false
                dialogProgressBar?.visibility = View.GONE
                dialogStatusText?.text = "Ошибка: ${st.error ?: "не удалось скачать обновление"}"
                dialogPositiveButton?.isEnabled = true
                dialogPositiveButton?.text = "Повторить"
                dialogNegativeButton?.isEnabled = true
                updateDialog?.let { if (it.isShowing) it.setCancelable(true) }
            }
            else -> uiHandler.postDelayed({ pollDownloadProgress() }, 300)
        }
    }

    private fun startInstallFromDialog() {
        engine.updateManager.installUpdate()
        val st = engine.updateManager.state
        if (st.state == "installing" || st.state == "need_permission") {
            // Системное окно подтверждения установки открывается само; наш диалог закрываем.
            dialogPolling = false
            dialogDownloading = false
            updateDialog?.dismiss()
            updateDialog = null
            if (st.state == "need_permission") {
                Toast.makeText(this, "Разрешите установку обновлений для «Садка» в настройках и вернитесь в приложение", Toast.LENGTH_LONG).show()
            }
        } else if (st.state == "error") {
            dialogDownloading = false
            dialogPolling = false
            dialogStatusText?.text = "Ошибка: ${st.error ?: "не удалось запустить установку"}"
            dialogPositiveButton?.isEnabled = true
            dialogPositiveButton?.text = "Повторить"
            dialogNegativeButton?.isEnabled = true
            updateDialog?.let { if (it.isShowing) it.setCancelable(true) }
        }
    }

    // =========================================================================
    //  WebView: прогресс, ошибки, разрешения, back
    // =========================================================================

    private fun hideProgress() {
        progress.visibility = View.GONE
        errorOverlay?.let { root.removeView(it) }
        errorOverlay = null
        webView.visibility = View.VISIBLE
    }

    private fun showError(message: String) {
        progress.visibility = View.GONE
        errorOverlay?.let { root.removeView(it) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            setBackgroundColor(Color.parseColor("#F3F6EF"))
        }
        val titleView = TextView(this).apply {
            text = "🌱 Садок"
            textSize = 26f
            setTextColor(Color.parseColor("#1E2A19"))
            gravity = Gravity.CENTER
        }
        val messageView = TextView(this).apply {
            text = message
            textSize = 16f
            setTextColor(Color.parseColor("#62705B"))
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 36)
        }
        val retryButton = Button(this).apply {
            text = "Повторить"
            setOnClickListener {
                errorOverlay?.let { root.removeView(it) }
                errorOverlay = null
                progress.visibility = View.VISIBLE
                launchWebUi()
            }
        }
        box.addView(titleView)
        box.addView(messageView)
        box.addView(retryButton)
        root.addView(box, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        errorOverlay = box
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                try {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
                } catch (e: Exception) {
                    Log.w(TAG, "Разрешение на уведомления: ${e.message}")
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val dialog = updateDialog
        if (dialog != null && dialog.isShowing) {
            dismissUpdateDialog()
            return
        }
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        dialogPolling = false
        uiHandler.removeCallbacksAndMessages(null)
        try {
            updateDialog?.dismiss()
            updateDialog = null
        } catch (e: Exception) {
            // ignore
        }
        try {
            filePathCallback?.onReceiveValue(null)
        } catch (e: Exception) {
            // ignore
        }
        filePathCallback = null
        cameraPhotoUri = null
        try {
            if (::webView.isInitialized) {
                webView.stopLoading()
                webView.destroy()
            }
        } catch (e: Exception) {
            // ignore
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SadokMain"
        private const val REQ_PICK_PHOTO = 4107
    }
}
