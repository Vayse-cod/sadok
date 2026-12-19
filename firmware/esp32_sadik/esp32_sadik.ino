// ============================================================================
//  «Садок» — прошивка контроллера автополива на ESP32 (Arduino framework).
//
//  Что делает:
//   • читает до 4 ёмкостных датчиков влажности почвы (ADC1) и отправляет телеметрию;
//   • опрашивает команды сервера (water_on / water_off / stop_all) и подтверждает выполнение;
//   • управляет реле клапанов: включает по команде и САМ выключает по таймеру;
//   • fail-safe: при старте все реле выключены; просроченные команды не выполняются;
//     при зависании/потере Wi-Fi дольше WIFI_LOST_STOP_MS клапаны аварийно закрываются;
//   • команды «dose» и любые неизвестные типы НИКОГДА не выполняются.
//
//  Требуются библиотеки ArduinoJson 7.x и PubSubClient 2.8+ (PlatformIO:
//  bblanchon/ArduinoJson@^7.0.4, knolleary/PubSubClient@^2.8).
//  Схема подключения и калибровка — в README.md рядом с этим файлом и в docs/hardware.md.
//
//  Удалённое управление (необязательно): если в config.h задан MQTT_HOST, контроллер
//  сам подключается к MQTT-брокеру (исходящее соединение, рекомендуется TLS) и обменивается
//  командами/телеметрией с телефоном через брокер. Локальный HTTP-сервер остаётся запасным
//  вариантом (MQTT выключен, брокер недоступен или MQTT не настроен).
// ============================================================================
#include <WiFi.h>
#include <HTTPClient.h>
#include <ArduinoJson.h>
#include <time.h>
#include <math.h>
#include "config.h"

#ifndef FW_VERSION
#define FW_VERSION "sadik-esp32/1.0.0"
#endif

// ---------------------------------------------------------------------------
//  MQTT: значения по умолчанию для старых config.h без MQTT-настроек.
//  MQTT_HOST пуст → MQTT выключен, прошивка работает как раньше (только HTTP).
// ---------------------------------------------------------------------------
#ifndef MQTT_HOST
#define MQTT_HOST ""
#endif
#ifndef MQTT_PORT
#define MQTT_PORT 8883
#endif
#ifndef MQTT_TLS
#define MQTT_TLS 1
#endif
#ifndef MQTT_ROOT_CA
#define MQTT_ROOT_CA ""
#endif
#ifndef MQTT_INSECURE
#define MQTT_INSECURE 0
#endif
#ifndef MQTT_USER
#define MQTT_USER ""
#endif
#ifndef MQTT_PASSWORD
#define MQTT_PASSWORD ""
#endif
#ifndef MQTT_TOPIC_PREFIX
#define MQTT_TOPIC_PREFIX "sadok/v1"
#endif
#ifndef MQTT_RECONNECT_MS
#define MQTT_RECONNECT_MS 5000UL
#endif
#ifndef MQTT_STATUS_INTERVAL_MS
#define MQTT_STATUS_INTERVAL_MS 30000UL
#endif
#ifndef MQTT_BUFFER_SIZE
#define MQTT_BUFFER_SIZE 2048
#endif

#include <PubSubClient.h>
#if MQTT_TLS
#include <WiFiClientSecure.h>
#endif
#include <mbedtls/sha256.h>

static const uint8_t RELAY_PINS[NUM_CHANNELS] = RELAY_PINS_CFG;
static const uint8_t MOISTURE_PINS[NUM_CHANNELS] = MOISTURE_PINS_CFG;
static const int MOISTURE_DRY_RAW[NUM_CHANNELS] = MOISTURE_DRY_RAW_CFG;
static const int MOISTURE_WET_RAW[NUM_CHANNELS] = MOISTURE_WET_RAW_CFG;

#ifndef WIFI_LOST_STOP_MS
#define WIFI_LOST_STOP_MS 600000UL
#endif
#ifndef TELEMETRY_INTERVAL_MS
#define TELEMETRY_INTERVAL_MS 5000UL
#endif
#ifndef COMMAND_POLL_MS
#define COMMAND_POLL_MS 2000UL
#endif
#ifndef HTTP_TIMEOUT_MS
#define HTTP_TIMEOUT_MS 5000
#endif
#ifndef MAX_PULSE_SEC
#define MAX_PULSE_SEC 1800UL
#endif
#ifndef MAX_SIMULTANEOUS_RELAYS
#define MAX_SIMULTANEOUS_RELAYS 4
#endif

// ---------------------------------------------------------------------------
//  Состояние каналов и команд
// ---------------------------------------------------------------------------
struct ChannelState {
  bool relayOn = false;
  bool jobActive = false;
  unsigned long jobStartedMs = 0;
  unsigned long jobDurationMs = 0;
};

static ChannelState channels[NUM_CHANNELS];

static const int RECENT_MAX = 10;
static String recentIds[RECENT_MAX];
static int recentPos = 0;

static WiFiClient wifiClient;
static String baseUrl;
static uint32_t seq = 0;
static unsigned long lastTelemetryMs = 0;
static unsigned long lastPollMs = 0;
static unsigned long wifiLostSinceMs = 0;
static bool wifiWasConnected = false;
static bool ntpStarted = false;
static bool failsafeFaultPending = false;   // однократно сообщить серверу об аварийном закрытии

// ---------------------------------------------------------------------------
//  Реле
// ---------------------------------------------------------------------------
static void writeRelayPin(int idx, bool on) {
  digitalWrite(RELAY_PINS[idx], (on == (RELAY_ACTIVE_LOW != 0)) ? LOW : HIGH);
}

static void setRelay(int idx, bool on) {
  channels[idx].relayOn = on;
  writeRelayPin(idx, on);
}

static void stopChannel(int idx, bool rememberFault = false) {
  channels[idx].jobActive = false;
  channels[idx].jobDurationMs = 0;
  if (channels[idx].relayOn) setRelay(idx, false);
  if (rememberFault) failsafeFaultPending = true;
}

static void stopAllChannels(bool rememberFault = false) {
  for (int i = 0; i < NUM_CHANNELS; i++) stopChannel(i, rememberFault);
}

static int activeRelayCount() {
  int n = 0;
  for (int i = 0; i < NUM_CHANNELS; i++) if (channels[i].relayOn) n++;
  return n;
}

static bool anyRelayOn() { return activeRelayCount() > 0; }

// Выключение реле по таймеру — вызывается на каждом проходе loop().
static void serviceJobs() {
  unsigned long now = millis();
  for (int i = 0; i < NUM_CHANNELS; i++) {
    if (channels[i].jobActive && channels[i].jobDurationMs > 0 &&
        (unsigned long)(now - channels[i].jobStartedMs) >= channels[i].jobDurationMs) {
      stopChannel(i, false);
      Serial.printf("[job] канал %d: время вышло, реле выключено\n", i + 1);
    }
  }
}

// ---------------------------------------------------------------------------
//  Датчики влажности
// ---------------------------------------------------------------------------
static void sensorsPower(bool on) {
#if MOISTURE_POWER_PIN >= 0
  digitalWrite(MOISTURE_POWER_PIN, on ? HIGH : LOW);
#else
  (void)on;
#endif
}

// Возвращает среднее сырое значение АЦП (0..4095) или -1 при ошибке.
static int readMoistureRaw(int idx) {
  sensorsPower(true);
  delay(120);                        // стабилизация питания датчика
  uint32_t sum = 0;
  int n = 0;
  for (int i = 0; i < 16; i++) {
    int v = analogRead(MOISTURE_PINS[idx]);
    if (v >= 0) { sum += (uint32_t)v; n++; }
    delay(6);
  }
  sensorsPower(false);
  if (n == 0) return -1;
  return (int)(sum / (uint32_t)n);
}

// Перевод сырого значения в проценты влажности по двум точкам калибровки.
static float rawToPercent(int idx, int raw) {
  int dry = MOISTURE_DRY_RAW[idx];
  int wet = MOISTURE_WET_RAW[idx];
  if (dry == wet) return 0.0f;
  float pct = 100.0f * (float)(dry - raw) / (float)(dry - wet);
  if (pct < 0.0f) pct = 0.0f;
  if (pct > 100.0f) pct = 100.0f;
  return pct;
}

// ---------------------------------------------------------------------------
//  Вспомогательные функции: время, список выполненных команд
// ---------------------------------------------------------------------------
// Разбор ISO-8601 UTC "YYYY-MM-DDTHH:MM:SS+00:00" в epoch (без зависимости от TZ).
static time_t epochFromIso(const String& iso) {
  if (iso.length() < 19) return 0;
  int Y = iso.substring(0, 4).toInt();
  int M = iso.substring(5, 7).toInt();
  int D = iso.substring(8, 10).toInt();
  int h = iso.substring(11, 13).toInt();
  int m = iso.substring(14, 16).toInt();
  int s = iso.substring(17, 19).toInt();
  if (Y < 2020 || M < 1 || M > 12 || D < 1 || D > 31) return 0;
  // days_from_civil (Howard Hinnant)
  int y = Y - (M <= 2 ? 1 : 0);
  int era = (y >= 0 ? y : y - 399) / 400;
  unsigned yoe = (unsigned)(y - era * 400);
  unsigned doy = (153u * (unsigned)(M + (M > 2 ? -3 : 9)) + 2u) / 5u + (unsigned)D - 1u;
  unsigned doe = yoe * 365u + yoe / 4u - yoe / 100u + doy;
  long days = (long)era * 146097L + (long)doe - 719468L;
  long tzOffset = 0;
  if (iso.length() >= 25 && (iso.charAt(19) == '+' || iso.charAt(19) == '-')) {
    int sign = (iso.charAt(19) == '-') ? -1 : 1;
    int oh = iso.substring(20, 22).toInt();
    int om = iso.substring(23, 25).toInt();
    tzOffset = (long)sign * (long)(oh * 3600 + om * 60);
  }
  return (time_t)((long)days * 86400L + (long)h * 3600L + (long)m * 60L + (long)s - tzOffset);
}

static bool clockSynced() {
  // После 14.11.2023. Пока NTP не синхронизировал часы, команды полива не выполняем (fail-safe).
  return time(nullptr) > 1700000000;
}

static bool wasExecuted(const String& id) {
  for (int i = 0; i < RECENT_MAX; i++) {
    if (recentIds[i].length() > 0 && recentIds[i] == id) return true;
  }
  return false;
}

static void rememberExecuted(const String& id) {
  recentIds[recentPos] = id;
  recentPos = (recentPos + 1) % RECENT_MAX;
}

// ---------------------------------------------------------------------------
//  HTTP-клиент
// ---------------------------------------------------------------------------
static bool httpGet(const String& path, String& out, int& code) {
  HTTPClient http;
  http.setTimeout(HTTP_TIMEOUT_MS);
  http.setReuse(false);
  if (!http.begin(wifiClient, baseUrl + path)) { code = -1; return false; }
  http.addHeader("Authorization", String("Bearer ") + DEVICE_TOKEN);
  code = http.GET();
  if (code > 0) out = http.getString();
  http.end();
  return code == 200;
}

static bool httpPostJson(const String& path, const String& body, String& out, int& code) {
  HTTPClient http;
  http.setTimeout(HTTP_TIMEOUT_MS);
  http.setReuse(false);
  if (!http.begin(wifiClient, baseUrl + path)) { code = -1; return false; }
  http.addHeader("Content-Type", "application/json");
  http.addHeader("Authorization", String("Bearer ") + DEVICE_TOKEN);
  code = http.POST((uint8_t*)body.c_str(), body.length());
  if (code > 0) out = http.getString();
  http.end();
  return code >= 200 && code < 300;
}

// ---------------------------------------------------------------------------
//  MQTT-ретранслятор (необязательный транспорт; MQTT_HOST пуст → только HTTP)
// ---------------------------------------------------------------------------
// Контроллер и телефон сами подключаются к брокеру исходящим соединением, поэтому могут
// быть в разных сетях. Топики строятся из hash16 = первые 16 hex-символов SHA-256(DEVICE_TOKEN);
// сам токен никогда не попадает в топики и payload'ы:
//   sadok/v1/<hash16>/telemetry, /status, /ack  — публикует контроллер (QoS 0, без retain);
//   sadok/v1/<hash16>/cmd                       — контроллер подписан (QoS 0).
static bool mqttEnabled = false;
static String mqttHash16;
static String mqttTopicTelemetry;
static String mqttTopicStatus;
static String mqttTopicAck;
static String mqttTopicCmd;
static bool mqttWasConnected = false;
static unsigned long mqttLastAttemptMs = 0;
static unsigned long mqttBackoffMs = MQTT_RECONNECT_MS;
static unsigned long mqttLastStatusMs = 0;
static const char MQTT_WILL_PAYLOAD[] = "{\"online\":false}";
static char mqttCmdBuf[1024];          // входящая команда (JSON) из MQTT-топика cmd
static unsigned int mqttCmdLen = 0;
static bool mqttCmdPending = false;    // callback только копит байты, разбор — в loop()

#if MQTT_TLS
static WiFiClientSecure mqttNet;
#else
static WiFiClient mqttNet;
#endif
static PubSubClient mqttClient(mqttNet);

// hash16 = первые 8 байт SHA-256(DEVICE_TOKEN как UTF-8) в hex (нижний регистр).
static String hash16ForToken(const char* token) {
  unsigned char digest[32];
  mbedtls_sha256_context ctx;
  mbedtls_sha256_init(&ctx);
  mbedtls_sha256_starts(&ctx, 0);   // 0 — SHA-256 (не SHA-224)
  mbedtls_sha256_update(&ctx, (const unsigned char*)token, strlen(token));
  mbedtls_sha256_finish(&ctx, digest);
  mbedtls_sha256_free(&ctx);
  static const char hexDigits[] = "0123456789abcdef";
  String out;
  out.reserve(16);
  for (int i = 0; i < 8; i++) {
    out += hexDigits[(digest[i] >> 4) & 0x0F];
    out += hexDigits[digest[i] & 0x0F];
  }
  return out;
}

// Публикация QoS 0, без retain. false — MQTT не подключён или пакет не поместился в буфер.
static bool publishMqtt(const String& topic, const String& payload) {
  if (!mqttEnabled || !mqttClient.connected()) return false;
  bool ok = mqttClient.publish(topic.c_str(), payload.c_str(), false);
  if (!ok) Serial.printf("[mqtt] ошибка публикации в %s (%u байт)\n", topic.c_str(), (unsigned)payload.length());
  return ok;
}

// Статус online: сразу после подключения к брокеру и периодически (MQTT_STATUS_INTERVAL_MS).
// При нештатном обрыве брокер сам опубликует will {"online":false} в топик статуса.
static bool publishMqttStatus() {
  JsonDocument doc;
  doc["online"] = true;
  doc["fw"] = FW_VERSION;
  doc["ts"] = (unsigned long)time(nullptr);
  String body;
  serializeJson(doc, body);
  if (publishMqtt(mqttTopicStatus, body)) {
    mqttLastStatusMs = millis();
    return true;
  }
  return false;
}

// Callback PubSubClient: только копируем payload в статический буфер (с ограничением размера).
// Разбор JSON и выполнение команды — в loop() (processMqttCommand), не внутри callback.
static void mqttCallback(char* topic, uint8_t* payload, unsigned int length) {
  if (strcmp(topic, mqttTopicCmd.c_str()) != 0) return;   // чужие топики игнорируем
  if (mqttCmdPending) {
    Serial.println("[mqtt] предыдущая команда ещё не обработана — новая отброшена");
    return;
  }
  if (length == 0 || length >= sizeof(mqttCmdBuf)) {
    Serial.printf("[mqtt] команда отклонена: недопустимый размер %u байт\n", (unsigned)length);
    return;
  }
  memcpy(mqttCmdBuf, payload, length);
  mqttCmdBuf[length] = '\0';
  mqttCmdLen = length;
  mqttCmdPending = true;
}

// Разовая настройка MQTT в setup(). Сетевой клиент (TLS) инициализируется только при заданном MQTT_HOST.
static void setupMqtt() {
  mqttEnabled = strlen(MQTT_HOST) > 0;
  if (!mqttEnabled) {
    Serial.println("[mqtt] выключен (MQTT_HOST пуст) — работа только через HTTP");
    return;
  }
  mqttHash16 = hash16ForToken(DEVICE_TOKEN);
  String prefix = String(MQTT_TOPIC_PREFIX);
  while (prefix.endsWith("/")) prefix.remove(prefix.length() - 1);
  String base = prefix + "/" + mqttHash16;
  mqttTopicTelemetry = base + "/telemetry";
  mqttTopicStatus = base + "/status";
  mqttTopicAck = base + "/ack";
  mqttTopicCmd = base + "/cmd";
  Serial.printf("[mqtt] брокер %s:%d%s, hash16=%s\n", MQTT_HOST, (int)MQTT_PORT, MQTT_TLS ? " (TLS)" : "", mqttHash16.c_str());

#if MQTT_TLS
  if (strlen(MQTT_ROOT_CA) > 0) {
    mqttNet.setCACert(MQTT_ROOT_CA);
  } else if (MQTT_INSECURE) {
    mqttNet.setInsecure();   // ТОЛЬКО для локальных тестов: проверка сертификата отключена
    Serial.println("[mqtt] ВНИМАНИЕ: проверка сертификата брокера отключена (MQTT_INSECURE=1)");
  } else {
    Serial.println("[mqtt] ОШИБКА: MQTT_TLS=1, но MQTT_ROOT_CA пуст. Вставьте корневой сертификат брокера (PEM) в config.h (MQTT_INSECURE=1 — только для локальных тестов). MQTT отключён, остаётся HTTP.");
    mqttEnabled = false;
    return;
  }
#endif

  // Ограничиваем сетевое ожидание: недоступный/зависший брокер не должен надолго
  // блокировать loop() (автозакрытие клапанов, failsafe и HTTP-fallback).
  mqttNet.setTimeout(5);                 // секунд: TCP-подключение и операции чтения/записи
#if MQTT_TLS
  mqttNet.setHandshakeTimeout(8);        // секунд: TLS-рукопожатие
#endif

  if (!mqttClient.setBufferSize(MQTT_BUFFER_SIZE)) {
    Serial.println("[mqtt] не удалось выделить буфер MQTT — MQTT отключён, остаётся HTTP");
    mqttEnabled = false;
    return;
  }
  mqttClient.setKeepAlive(30);
  mqttClient.setServer(MQTT_HOST, MQTT_PORT);
  mqttClient.setCallback(mqttCallback);
  mqttBackoffMs = MQTT_RECONNECT_MS;
  mqttLastAttemptMs = millis() - MQTT_RECONNECT_MS;   // первая попытка — как только появится Wi-Fi
}

// ---------------------------------------------------------------------------
//  Телеметрия
// ---------------------------------------------------------------------------
// Собирает JSON телеметрии (общий для HTTP и MQTT; тело HTTP-запроса — те же байты, что и раньше).
static String buildTelemetryJson() {
  JsonDocument doc;
  doc["fw"] = FW_VERSION;
  doc["seq"] = ++seq;
  doc["rssi"] = WiFi.RSSI();
  doc["uptime_sec"] = (unsigned long)(millis() / 1000UL);

  JsonArray readings = doc["readings"].to<JsonArray>();
  JsonArray faults = doc["faults"].to<JsonArray>();
  for (int i = 0; i < NUM_CHANNELS; i++) {
    int raw = readMoistureRaw(i);
    if (raw < 0) {
      faults.add(String("moisture ch ") + String(i + 1) + ": read error");
      continue;
    }
    if (raw <= 3 || raw >= 4092) {
      // Полное насыщение АЦП — скорее всего, обрыв/КЗ датчика. Значение всё равно отправим, но с предупреждением.
      faults.add(String("moisture ch ") + String(i + 1) + ": sensor rail (raw=" + String(raw) + ")");
    }
    JsonObject r = readings.add<JsonObject>();
    r["ch"] = i + 1;
    r["type"] = "soil_moisture";
    r["value"] = roundf(rawToPercent(i, raw) * 10.0f) / 10.0f;
  }
  JsonObject relays = doc["relays"].to<JsonObject>();
  for (int i = 0; i < NUM_CHANNELS; i++) {
    relays[String(i + 1)] = channels[i].relayOn ? "on" : "off";
  }
  if (failsafeFaultPending) {
    faults.add("relays closed by failsafe (wifi lost or timeout)");
  }

  String body;
  serializeJson(doc, body);
  return body;
}

// Телеметрия: через MQTT, если он включён и подключён; иначе — HTTP POST, как раньше.
static void sendTelemetry() {
  String body = buildTelemetryJson();
  if (mqttEnabled && mqttClient.connected()) {
    if (publishMqtt(mqttTopicTelemetry, body)) {
      failsafeFaultPending = false;
    } else {
      Serial.println("[telemetry] ошибка публикации MQTT");
    }
    return;
  }
  String response;
  int code = 0;
  bool ok = httpPostJson("/api/device/telemetry", body, response, code);
  if (ok) {
    failsafeFaultPending = false;
  } else {
    Serial.printf("[telemetry] ошибка HTTP %d\n", code);
  }
}

// ---------------------------------------------------------------------------
//  Подтверждения и команды
// ---------------------------------------------------------------------------
// HTTP-тело подтверждения — как раньше: {"status":...,"result":{...}}.
// В MQTT-топике ack нет id команды, поэтому MQTT-ack дополнительно несёт "id" и "error":
// {"id":"...","status":"...","result":{...},"error":"..."}.
static void sendAck(const String& id, const String& status, const String& error,
                    bool started = false, int channelIdx = -1, long durationSec = -1) {
  bool viaMqtt = mqttEnabled && mqttClient.connected();
  JsonDocument doc;
  if (viaMqtt) doc["id"] = id;
  doc["status"] = status;
  JsonObject result = doc["result"].to<JsonObject>();
  if (started) {
    result["started"] = true;
    result["channel"] = channelIdx + 1;
    result["duration_sec"] = durationSec;
  }
  if (error.length() > 0) result["error"] = error;
  if (viaMqtt) doc["error"] = error;
  String body;
  serializeJson(doc, body);
  if (viaMqtt) {
    if (!publishMqtt(mqttTopicAck, body)) Serial.printf("[ack] команда %s: ошибка публикации MQTT\n", id.c_str());
    return;
  }
  String response;
  int code = 0;
  bool ok = httpPostJson(String("/api/device/commands/") + id + "/ack", body, response, code);
  if (!ok) Serial.printf("[ack] команда %s: ошибка HTTP %d\n", id.c_str(), code);
}

static void handleWaterOn(const String& id, JsonObject payload, const String& expiresAt) {
  int ch = payload["channel"] | 0;
  long durationSec = payload["duration_sec"] | 0;
  if (ch < 1 || ch > NUM_CHANNELS) { sendAck(id, "failed", "bad channel"); return; }
  if (durationSec <= 0 || (unsigned long)durationSec > MAX_PULSE_SEC) {
    sendAck(id, "failed", "duration_sec out of range"); return;
  }
  if (!clockSynced()) { sendAck(id, "failed", "clock not synced (NTP)"); return; }
  time_t expEpoch = epochFromIso(expiresAt);
  time_t nowEpoch = time(nullptr);
  if (expEpoch == 0) { sendAck(id, "failed", "missing expires_at"); return; }
  if (nowEpoch > expEpoch) { sendAck(id, "failed", "command expired"); return; }
  if (channels[ch - 1].relayOn || activeRelayCount() >= MAX_SIMULTANEOUS_RELAYS) {
    sendAck(id, "failed", "busy: relay limit reached"); return;
  }
  ChannelState& c = channels[ch - 1];
  c.jobActive = true;
  c.jobStartedMs = millis();
  c.jobDurationMs = (unsigned long)durationSec * 1000UL;
  setRelay(ch - 1, true);
  rememberExecuted(id);
  Serial.printf("[cmd] water_on: канал %d, %ld с\n", ch, durationSec);
  sendAck(id, "done", "", true, ch - 1, durationSec);
}

static void handleWaterOff(const String& id, JsonObject payload) {
  int ch = payload["channel"] | 0;
  if (ch < 1 || ch > NUM_CHANNELS) { sendAck(id, "failed", "bad channel"); return; }
  stopChannel(ch - 1, false);
  rememberExecuted(id);
  Serial.printf("[cmd] water_off: канал %d\n", ch);
  sendAck(id, "done", "");
}

static void handleStopAll(const String& id) {
  stopAllChannels(false);
  rememberExecuted(id);
  Serial.println("[cmd] stop_all");
  sendAck(id, "done", "");
}

static void handleCommand(JsonObject cmd) {
  String id = cmd["id"] | "";
  String type = cmd["type"] | "";
  if (id.length() == 0) return;
  JsonObject payload = cmd["payload"].as<JsonObject>();
  String expiresAt = cmd["expires_at"] | "";

  if (wasExecuted(id) && (type == "water_on" || type == "water_off" || type == "stop_all")) {
    sendAck(id, "done", "already executed");
    return;
  }
  if (type == "water_on") {
    handleWaterOn(id, payload, expiresAt);
  } else if (type == "water_off") {
    handleWaterOff(id, payload);
  } else if (type == "stop_all") {
    handleStopAll(id);
  } else {
    // «dose», «spray» и любые другие типы в этой прошивке не поддерживаются и не выполняются.
    Serial.printf("[cmd] отклонена неподдерживаемая команда: %s\n", type.c_str());
    sendAck(id, "failed", "unsupported command");
  }
}

static void pollCommands() {
  String payload;
  int code = 0;
  if (!httpGet("/api/device/commands", payload, code)) {
    if (code != 200) Serial.printf("[poll] ошибка HTTP %d\n", code);
    return;
  }
  JsonDocument doc;
  DeserializationError err = deserializeJson(doc, payload);
  if (err) { Serial.printf("[poll] JSON error: %s\n", err.c_str()); return; }
  JsonArray cmds = doc["commands"].as<JsonArray>();
  for (JsonObject cmd : cmds) handleCommand(cmd);
}

// Разбор команды, принятой по MQTT (буфер заполнен mqttCallback внутри mqttClient.loop()).
// Команда — один JSON-объект {id,type,payload,expires_at} (та же форма, что элемент
// списка commands в HTTP GET /api/device/commands), обрабатывается общим handleCommand().
static void processMqttCommand() {
  if (!mqttCmdPending) return;
  mqttCmdPending = false;
  JsonDocument doc;
  DeserializationError err = deserializeJson(doc, mqttCmdBuf, mqttCmdLen);
  if (err) {
    Serial.printf("[mqtt] команда отклонена: ошибка JSON (%s)\n", err.c_str());
    return;
  }
  JsonObject cmd = doc.as<JsonObject>();
  if (cmd.isNull()) {
    Serial.println("[mqtt] команда отклонена: ожидался JSON-объект");
    return;
  }
  handleCommand(cmd);
}

// Неблокирующее обслуживание MQTT в loop(): приём/отправка, статус, переподключение с backoff.
// Пока MQTT не подключён (или выключен), команды по-прежнему забираются по HTTP (pollCommands).
static void maintainMqtt() {
  if (!mqttEnabled) return;
  if (WiFi.status() != WL_CONNECTED) {
    if (mqttClient.connected()) mqttClient.disconnect();
    mqttWasConnected = false;
    mqttCmdPending = false;   // недоставленную команду не выполняем после обрыва
    return;
  }

  unsigned long now = millis();
  if (mqttClient.connected()) {
    mqttClient.loop();          // принять входящие пакеты (callback копирует команду в буфер)
    processMqttCommand();       // выполнить команду уже вне callback
    if (!mqttClient.connected()) {
      // соединение оборвалось прямо во время loop() — переподключимся ниже на следующей итерации
      mqttWasConnected = false;
      mqttLastAttemptMs = now;
      return;
    }
    if ((unsigned long)(now - mqttLastStatusMs) >= MQTT_STATUS_INTERVAL_MS) {
      publishMqttStatus();
      // Дешёвое самовосстановление подписки на команды (например, если брокер отклонил SUBSCRIBE по ACL).
      mqttClient.subscribe(mqttTopicCmd.c_str(), 0);
    }
    return;
  }

  if (mqttWasConnected) {
    mqttWasConnected = false;
    Serial.println("[mqtt] соединение с брокером потеряно");
  }
  if ((unsigned long)(now - mqttLastAttemptMs) < mqttBackoffMs) return;   // ждём очередную попытку
  mqttLastAttemptMs = now;
  Serial.printf("[mqtt] подключение к %s:%d…\n", MQTT_HOST, (int)MQTT_PORT);

  String clientId = String("sadok-esp32-") + mqttHash16;
  const char* user = strlen(MQTT_USER) > 0 ? MQTT_USER : nullptr;
  const char* pass = strlen(MQTT_PASSWORD) > 0 ? MQTT_PASSWORD : nullptr;
  // LWT: при нештатном обрыве брокер опубликует {"online":false} в топик статуса (QoS 0, без retain).
  bool ok = mqttClient.connect(clientId.c_str(), user, pass, mqttTopicStatus.c_str(), 0, false, MQTT_WILL_PAYLOAD);
  if (ok) {
    publishMqttStatus();
    if (!mqttClient.subscribe(mqttTopicCmd.c_str(), 0)) {
      // Без подписки на команды MQTT бесполезен (а HTTP-опрос был бы отключён) — переподключимся.
      Serial.println("[mqtt] не удалось подписаться на топик команд — переподключение");
      mqttClient.disconnect();
      mqttWasConnected = false;
      mqttBackoffMs = MQTT_RECONNECT_MS;
      mqttLastAttemptMs = millis();
      return;
    }
    mqttWasConnected = true;
    mqttBackoffMs = MQTT_RECONNECT_MS;
    Serial.println("[mqtt] подключено к брокеру");
    // Телеметрию отправим при ближайшей возможности (сразу после подключения).
    lastTelemetryMs = millis() - TELEMETRY_INTERVAL_MS;
  } else {
    int state = mqttClient.state();
    mqttBackoffMs = mqttBackoffMs * 2UL;
    if (mqttBackoffMs > 30000UL) mqttBackoffMs = 30000UL;
    Serial.printf("[mqtt] не удалось подключиться (state=%d), следующая попытка через %lu мс\n", state, mqttBackoffMs);
  }
}

// ---------------------------------------------------------------------------
//  Wi-Fi
// ---------------------------------------------------------------------------
static void startWifi() {
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  WiFi.persistent(false);
  WiFi.setSleep(false);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  Serial.printf("[wifi] подключение к %s…\n", WIFI_SSID);
}

static void maintainWifi() {
  unsigned long now = millis();
  if (WiFi.status() == WL_CONNECTED) {
    if (!wifiWasConnected) {
      wifiWasConnected = true;
      wifiLostSinceMs = 0;
      Serial.print("[wifi] подключено, IP: ");
      Serial.println(WiFi.localIP());
      if (!ntpStarted) {
        ntpStarted = true;
        configTime(0, 0, NTP_SERVER_1, NTP_SERVER_2, NTP_SERVER_3);
        Serial.println("[ntp] синхронизация времени…");
      }
    }
    return;
  }
  // Соединение потеряно
  if (wifiWasConnected) {
    wifiWasConnected = false;
    wifiLostSinceMs = now;
    Serial.println("[wifi] соединение потеряно");
  } else if (wifiLostSinceMs == 0) {
    wifiLostSinceMs = now;
  }
  // Аварийное закрытие клапанов при длительной потере связи
  if (anyRelayOn() && (unsigned long)(now - wifiLostSinceMs) > WIFI_LOST_STOP_MS) {
    Serial.println("[failsafe] нет Wi-Fi дольше лимита — закрываю все клапаны!");
    stopAllChannels(true);
  }
  // Переподключение раз в 15 секунд: по возможности чередуем основную и резервную сеть.
  static unsigned long lastReconnectAttempt = 0;
  static bool useBackup = false;
  if ((unsigned long)(now - lastReconnectAttempt) > 15000UL) {
    lastReconnectAttempt = now;
    WiFi.disconnect();
#if defined(WIFI_SSID_2) && defined(WIFI_PASSWORD_2)
    if (strlen(WIFI_SSID_2) > 0 && useBackup) {
      Serial.printf("[wifi] переподключение к резервной сети %s…\n", WIFI_SSID_2);
      WiFi.begin(WIFI_SSID_2, WIFI_PASSWORD_2);
    } else {
      Serial.printf("[wifi] переподключение к %s…\n", WIFI_SSID);
      WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
    }
    useBackup = !useBackup;
#else
    Serial.printf("[wifi] переподключение к %s…\n", WIFI_SSID);
    WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
#endif
  }
}

// ---------------------------------------------------------------------------
//  setup / loop
// ---------------------------------------------------------------------------
void setup() {
  Serial.begin(115200);
  delay(80);
  Serial.println();
  Serial.println("=== Садок: контроллер полива ESP32 ===");

  // 1. СНАЧАЛА безопасное состояние: все реле выключены.
  for (int i = 0; i < NUM_CHANNELS; i++) {
    pinMode(RELAY_PINS[i], OUTPUT);
    writeRelayPin(i, false);
    channels[i] = ChannelState();
  }
#if MOISTURE_POWER_PIN >= 0
  pinMode(MOISTURE_POWER_PIN, OUTPUT);
  digitalWrite(MOISTURE_POWER_PIN, LOW);
#endif
#if STATUS_LED_PIN >= 0
  pinMode(STATUS_LED_PIN, OUTPUT);
  digitalWrite(STATUS_LED_PIN, HIGH);
#endif
  analogReadResolution(12);
  // Диапазон АЦП 0–3,3 В (12 дБ): ADC_11db — enum-константа (не макрос), есть в Arduino-ESP32 2.x и 3.x.
  analogSetAttenuation(ADC_11db);

  baseUrl = String(SERVER_BASE_URL);
  while (baseUrl.endsWith("/")) baseUrl.remove(baseUrl.length() - 1);

  startWifi();
  setupMqtt();
  lastTelemetryMs = millis() - TELEMETRY_INTERVAL_MS;   // отправить телеметрию сразу после подключения
  lastPollMs = millis();
}

void loop() {
  serviceJobs();          // таймеры полива работают всегда, даже без Wi-Fi
  maintainWifi();
  maintainMqtt();         // MQTT (если включён): неблокирующе, с переподключением и fallback на HTTP

  if (WiFi.status() == WL_CONNECTED) {
    unsigned long now = millis();
    if ((unsigned long)(now - lastTelemetryMs) >= TELEMETRY_INTERVAL_MS) {
      lastTelemetryMs = now;
      sendTelemetry();    // MQTT, если подключён, иначе HTTP
    }
    // Команды: при подключённом MQTT приходят через callback; иначе — HTTP-опрос (запасной путь в LAN).
    if (!(mqttEnabled && mqttClient.connected()) &&
        (unsigned long)(now - lastPollMs) >= COMMAND_POLL_MS) {
      lastPollMs = now;
      pollCommands();
    }
  }
  delay(10);
}
