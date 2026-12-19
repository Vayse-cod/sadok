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
//  Требуется библиотека ArduinoJson 7.x (PlatformIO: bblanchon/ArduinoJson@^7.0.4).
//  Схема подключения и калибровка — в README.md рядом с этим файлом и в docs/hardware.md.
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
//  Телеметрия
// ---------------------------------------------------------------------------
static void sendTelemetry() {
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
static void sendAck(const String& id, const String& status, const String& error,
                    bool started = false, int channelIdx = -1, long durationSec = -1) {
  JsonDocument doc;
  doc["status"] = status;
  JsonObject result = doc["result"].to<JsonObject>();
  if (started) {
    result["started"] = true;
    result["channel"] = channelIdx + 1;
    result["duration_sec"] = durationSec;
  }
  if (error.length() > 0) result["error"] = error;
  String body;
  serializeJson(doc, body);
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
  // Диапазон АЦП 0–3,3 В. Имена констант различаются в Arduino-ESP32 2.x и 3.x.
#if defined(ADC_11db)
  analogSetAttenuation(ADC_11db);
#elif defined(ADC_ATTEN_DB_12)
  analogSetAttenuation(ADC_ATTEN_DB_12);
#elif defined(ADC_ATTEN_DB_11)
  analogSetAttenuation(ADC_ATTEN_DB_11);
#endif

  baseUrl = String(SERVER_BASE_URL);
  while (baseUrl.endsWith("/")) baseUrl.remove(baseUrl.length() - 1);

  startWifi();
  lastTelemetryMs = millis() - TELEMETRY_INTERVAL_MS;   // отправить телеметрию сразу после подключения
  lastPollMs = millis();
}

void loop() {
  serviceJobs();          // таймеры полива работают всегда, даже без Wi-Fi
  maintainWifi();

  if (WiFi.status() == WL_CONNECTED) {
    unsigned long now = millis();
    if ((unsigned long)(now - lastTelemetryMs) >= TELEMETRY_INTERVAL_MS) {
      lastTelemetryMs = now;
      sendTelemetry();
    }
    if ((unsigned long)(now - lastPollMs) >= COMMAND_POLL_MS) {
      lastPollMs = now;
      pollCommands();
    }
  }
  delay(10);
}
