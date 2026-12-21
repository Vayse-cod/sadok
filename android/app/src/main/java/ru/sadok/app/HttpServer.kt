package ru.sadok.app

import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.time.Instant
import java.util.concurrent.Executors

/**
 * Встроенный HTTP-сервер «Садка» на телефоне.
 * Обслуживает интерфейс приложения (статика + /api/v1), протокол контроллеров ESP32 (/api/device)
 * и /health. Слушает 0.0.0.0:<port>, чтобы контроллеры в Wi-Fi сети сада могли достучаться до телефона.
 */
class HttpServer(private val engine: Engine, private val port: Int) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    @Volatile
    private var running = false

    @Throws(Exception::class)
    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress("0.0.0.0", port), 64)
        serverSocket = ss
        running = true
        Thread({ acceptLoop(ss) }, "sadok-http-accept").start()
        Log.i(TAG, "HTTP-сервер запущен на порту $port")
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // ignore
        }
        serverSocket = null
        pool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            try {
                val sock = ss.accept()
                sock.soTimeout = 15000
                sock.tcpNoDelay = true
                pool.execute { handle(sock) }
            } catch (e: Exception) {
                if (running) Log.w(TAG, "accept: ${e.message}")
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                buf.write(b)
                if (buf.size() > 16384) break
            }
        }
        return buf.toString("UTF-8")
    }

    private fun parseQuery(raw: String): Map<String, String> {
        val out = HashMap<String, String>()
        if (raw.isEmpty()) return out
        for (pair in raw.split("&")) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val k = if (idx >= 0) pair.substring(0, idx) else pair
            val v = if (idx >= 0) pair.substring(idx + 1) else ""
            try {
                out[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            } catch (e: Exception) {
                out[k] = v
            }
        }
        return out
    }

    private fun handle(sock: Socket) {
        try {
            sock.use { s ->
                val input = BufferedInputStream(s.getInputStream())
                val out = BufferedOutputStream(s.getOutputStream())
                val reqLine = readLine(input) ?: return
                val parts = reqLine.split(" ").filter { it.isNotEmpty() }
                if (parts.size < 2) {
                    respondJson(out, 400, jsonObjectOf("detail" to "Некорректный запрос"))
                    return
                }
                val method = parts[0].uppercase()
                val target = parts[1]
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                if (len < 0 || len > 2_000_000) {
                    respondJson(out, 413, jsonObjectOf("detail" to "Слишком большой запрос"))
                    return
                }
                val bodyBytes = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(bodyBytes, read, len - read)
                    if (n < 0) break
                    read += n
                }
                val qIdx = target.indexOf('?')
                val rawPath = if (qIdx >= 0) target.substring(0, qIdx) else target
                val query = parseQuery(if (qIdx >= 0) target.substring(qIdx + 1) else "")
                val path = try {
                    URLDecoder.decode(rawPath, "UTF-8")
                } catch (e: Exception) {
                    rawPath
                }
                val clientIp = try {
                    s.inetAddress?.hostAddress
                } catch (e: Exception) {
                    null
                }
                route(method, path, query, headers, bodyBytes, clientIp, out)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Соединение: ${e.message}")
        }
    }

    private fun parseJsonBody(bodyBytes: ByteArray): JsonObject? {
        if (bodyBytes.isEmpty()) return null
        return try {
            val text = String(bodyBytes, Charsets.UTF_8).trim()
            if (text.isEmpty()) null else JsonParser.parseString(text).asJsonObject
        } catch (e: Exception) {
            throw ApiException(400, "Некорректный JSON в теле запроса")
        }
    }

    private fun route(
        method: String, path: String, query: Map<String, String>, headers: Map<String, String>,
        bodyBytes: ByteArray, clientIp: String?, out: BufferedOutputStream,
    ) {
        if (path == "/health" && (method == "GET" || method == "HEAD")) {
            respondJson(out, 200, jsonObjectOf("ok" to true, "version" to Engine.VERSION, "time" to TimeUtil.iso(engine.now())))
            return
        }
        if (path.startsWith("/api/")) {
            val now = engine.now()
            if (path.startsWith("/api/device/")) {
                handleDeviceApi(method, path, headers, bodyBytes, clientIp, now, out)
                return
            }
            if (path.startsWith("/api/v1/") || path == "/api/auth/status") {
                val jsonBody: JsonObject? = try {
                    parseJsonBody(bodyBytes)
                } catch (e: ApiException) {
                    respondJson(out, e.status, jsonObjectOf("detail" to e.detail))
                    return
                }
                // Проверка/скачивание обновлений ходят в GitHub по сети, а агроном считает модель и прогноз погоды —
                // не держим общую блокировку движка, чтобы не задерживать телеметрию и такт автополива.
                val res = if (path.startsWith("/api/v1/update/") || path.startsWith("/api/v1/agro/")) {
                    engine.handleOwnerApi(method, path, query, jsonBody, now, clientIp)
                } else {
                    synchronized(engine.lock) { engine.handleOwnerApi(method, path, query, jsonBody, now, clientIp) }
                }
                respondJson(out, res.status, res.body)
                return
            }
            respondJson(out, 404, jsonObjectOf("detail" to "Метод API не найден: $method $path"))
            return
        }
        serveStatic(method, path, out)
    }

    private fun handleDeviceApi(
        method: String, path: String, headers: Map<String, String>, bodyBytes: ByteArray,
        clientIp: String?, now: Instant, out: BufferedOutputStream,
    ) {
        val auth = headers["authorization"].orEmpty()
        val token = when {
            auth.lowercase().startsWith("bearer ") -> auth.substring(7).trim()
            else -> headers["x-device-token"]?.trim().orEmpty()
        }
        if (token.isBlank()) {
            respondJson(out, 401, jsonObjectOf("detail" to "Нужен токен устройства"))
            return
        }
        val device = engine.store.getDeviceByTokenHash(Store.sha256Hex(token))
        if (device == null) {
            respondJson(out, 401, jsonObjectOf("detail" to "Неизвестный токен устройства"))
            return
        }
        try {
            when {
                method == "POST" && path == "/api/device/telemetry" -> {
                    val body = parseJsonBody(bodyBytes) ?: JsonObject()
                    val (ok, payload) = synchronized(engine.lock) { handleTelemetryResponse(device, body, clientIp, now) }
                    respondJson(out, 200, payload)
                }
                method == "GET" && path == "/api/device/commands" -> {
                    val cmds = engine.commandsForDevice(device, now)
                    val arr = com.google.gson.JsonArray()
                    cmds.forEach { arr.add(it) }
                    respondJson(out, 200, jsonObjectOf("commands" to arr, "server_time" to TimeUtil.iso(now)))
                }
                method == "POST" && Regex("^/api/device/commands/([^/]+)/ack$").matches(path) -> {
                    val id = path.removePrefix("/api/device/commands/").removeSuffix("/ack")
                    val body = parseJsonBody(bodyBytes) ?: JsonObject()
                    val status = body.str("status") ?: ""
                    if (status != "done" && status != "failed") {
                        respondJson(out, 422, jsonObjectOf("detail" to "status: допустимо done или failed"))
                        return
                    }
                    val result = body.obj("result") ?: JsonObject()
                    val cmd = engine.store.getCommandByDevice(device.id, id)
                    if (cmd == null) {
                        respondJson(out, 404, jsonObjectOf("detail" to "Команда не найдена"))
                        return
                    }
                    if (cmd.type !in Irrigation.SUPPORTED_COMMANDS) {
                        respondJson(out, 400, jsonObjectOf("detail" to "Тип команды не поддерживается"))
                        return
                    }
                    val updated = engine.ackCommand(cmd, status, result, now)
                    respondJson(
                        out, 200,
                        jsonObjectOf("ok" to true, "command" to engine.serializeCommand(updated), "server_time" to TimeUtil.iso(now)),
                    )
                }
                else -> respondJson(out, 404, jsonObjectOf("detail" to "Метод API не найден: $method $path"))
            }
        } catch (e: ApiException) {
            respondJson(out, e.status, jsonObjectOf("detail" to e.detail))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка device API $method $path", e)
            respondJson(out, 500, jsonObjectOf("detail" to ("Внутренняя ошибка: " + (e.message ?: e.toString()))))
        }
    }

    /** Телеметрия: ответ 200 с телом (ok=true) или ошибка валидации — исключение. */
    private fun handleTelemetryResponse(device: Device, body: JsonObject, clientIp: String?, now: Instant): Pair<Boolean, JsonObject> {
        return Pair(true, engine.handleTelemetry(device, body, clientIp, now))
    }

    private fun mimeOf(rel: String): String = when (rel.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html; charset=utf-8"
        "js" -> "application/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "webmanifest" -> "application/manifest+json"
        "json" -> "application/json; charset=utf-8"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "svg" -> "image/svg+xml"
        "ico" -> "image/x-icon"
        "txt" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    private fun serveStatic(method: String, path: String, out: BufferedOutputStream) {
        if (method != "GET" && method != "HEAD") {
            respondJson(out, 405, jsonObjectOf("detail" to "Метод не поддерживается"))
            return
        }
        val headOnly = method == "HEAD"
        val rel: String? = when {
            path == "/" || path == "/index.html" -> "index.html"
            path == "/manifest.webmanifest" -> "manifest.webmanifest"
            path == "/sw.js" -> "sw.js"
            path == "/favicon.ico" -> "icons/icon-192.png"
            path.startsWith("/static/") -> path.removePrefix("/static/")
            else -> null
        }
        if (rel == null || rel.contains("..") || rel.startsWith("/")) {
            respondJson(out, 404, jsonObjectOf("detail" to "Не найдено"))
            return
        }
        try {
            val bytes = engine.context.assets.open("web/$rel").use { it.readBytes() }
            respond(out, 200, bytes, mimeOf(rel), mapOf("Cache-Control" to "no-cache"), headOnly)
        } catch (e: Exception) {
            respondJson(out, 404, jsonObjectOf("detail" to "Не найдено"))
        }
    }

    private fun respondJson(out: BufferedOutputStream, status: Int, obj: JsonObject) {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        respond(out, status, bytes, "application/json; charset=utf-8", emptyMap(), false)
    }

    private fun respond(
        out: BufferedOutputStream, status: Int, body: ByteArray, contentType: String,
        extra: Map<String, String>, headOnly: Boolean,
    ) {
        val reason = when (status) {
            200 -> "OK"; 201 -> "Created"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; 409 -> "Conflict"; 413 -> "Payload Too Large"; 422 -> "Unprocessable Entity"
            500 -> "Internal Server Error"; 502 -> "Bad Gateway"; else -> "OK"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        if (extra.isEmpty()) sb.append("Cache-Control: no-store\r\n")
        for ((k, v) in extra) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (!headOnly) out.write(body)
        out.flush()
    }

    companion object {
        private const val TAG = "SadokHttp"
    }
}

/** Запуск встроенного сервера (порт из настроек, по умолчанию 8000). Возвращает true при успехе. */
fun Engine.startServer(port: Int? = null): Boolean = synchronized(lock) {
    val desired = port ?: store.getSetting("server_port")?.toIntOrNull() ?: 8000
    if (serverRunning && serverPort == desired) {
        updateServerIp()
        return true
    }
    stopServer()
    return try {
        val s = HttpServer(this, desired)
        s.start()
        server = s
        serverPort = desired
        serverRunning = true
        serverError = null
        updateServerIp()
        true
    } catch (e: Exception) {
        serverRunning = false
        server = null
        serverError = "Не удалось запустить сервер на порту $desired: ${e.message ?: e.toString()}"
        Log.e("SadokServer", serverError ?: "", e)
        false
    }
}

fun Engine.stopServer() = synchronized(lock) {
    try {
        server?.stop()
    } catch (e: Exception) {
        // ignore
    }
    server = null
    serverRunning = false
}

private fun Engine.updateServerIp() {
    // IP вычисляется по запросу (NetworkUtil.wifiIp()), здесь только проверяем доступность.
    val ip = NetworkUtil.wifiIp()
    if (ip == null && serverError == null) serverError = null
}
