package ru.sadok.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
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
import android.widget.TextView

/**
 * Единственный экран приложения: WebView с локальным интерфейсом «Садка» (http://127.0.0.1:<port>/).
 * Вся логика и данные — в движке на телефоне; фоновый сервис держит сервер для ESP32.
 */
class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var root: FrameLayout
    private lateinit var engine: Engine
    private var errorOverlay: View? = null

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
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    showError("Не удалось открыть приложение: ${error?.description ?: "ошибка сети"}. Проверьте, что сервис «Садка» запущен.")
                }
            }
        }
        webView.webChromeClient = WebChromeClient()
        root.addView(webView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        progress = ProgressBar(this)
        root.addView(progress, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)

        requestNotificationPermissionIfNeeded()
        startGardenService()
        launchWebUi()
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
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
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
    }
}
