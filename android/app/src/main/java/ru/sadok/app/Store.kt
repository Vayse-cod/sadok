package ru.sadok.app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/** SQLite-хранилище приложения (порт схемы backend/app/db.py). */
class Db(context: Context) : SQLiteOpenHelper(context.applicationContext, "sadok.db", null, 3) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL(
            """CREATE TABLE devices (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, kind TEXT NOT NULL DEFAULT 'esp32',
               token_hash TEXT NOT NULL UNIQUE, last_seen_at TEXT, last_ip TEXT, firmware TEXT, state TEXT NOT NULL DEFAULT '{}', created_at TEXT NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE zones (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, device_id INTEGER,
               relay_channel INTEGER NOT NULL DEFAULT 1, sensor_channel INTEGER NOT NULL DEFAULT 1,
               moisture_min REAL NOT NULL DEFAULT 30, moisture_target REAL NOT NULL DEFAULT 45,
               pulse_sec INTEGER NOT NULL DEFAULT 90, max_daily_sec INTEGER NOT NULL DEFAULT 600,
               window1_start TEXT NOT NULL DEFAULT '06:00', window1_end TEXT NOT NULL DEFAULT '09:00',
               window2_start TEXT NOT NULL DEFAULT '18:00', window2_end TEXT NOT NULL DEFAULT '21:00',
               auto_enabled INTEGER NOT NULL DEFAULT 1, crop_note TEXT NOT NULL DEFAULT '', sort_order INTEGER NOT NULL DEFAULT 0,
               created_at TEXT NOT NULL)"""
        )
        db.execSQL(
            """CREATE TABLE garden_plants (id INTEGER PRIMARY KEY AUTOINCREMENT, plant_id TEXT NOT NULL, zone_id INTEGER,
               nickname TEXT NOT NULL DEFAULT '', planted_on TEXT, quantity INTEGER NOT NULL DEFAULT 1,
               notes TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL)"""
        )
        db.execSQL("CREATE TABLE readings (id INTEGER PRIMARY KEY AUTOINCREMENT, device_id INTEGER NOT NULL, ch INTEGER NOT NULL, type TEXT NOT NULL, value REAL NOT NULL, ts TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_readings_lookup ON readings(device_id, ch, type, ts)")
        db.execSQL(
            """CREATE TABLE commands (id TEXT PRIMARY KEY, device_id INTEGER NOT NULL, type TEXT NOT NULL, payload TEXT NOT NULL DEFAULT '{}',
               status TEXT NOT NULL DEFAULT 'pending', source TEXT NOT NULL DEFAULT 'auto', zone_id INTEGER, idem_key TEXT UNIQUE,
               created_at TEXT NOT NULL, sent_at TEXT, acked_at TEXT, expires_at TEXT, result TEXT, error TEXT)"""
        )
        db.execSQL("CREATE INDEX idx_commands_device_status ON commands(device_id, status)")
        db.execSQL(
            """CREATE TABLE watering_events (id INTEGER PRIMARY KEY AUTOINCREMENT, zone_id INTEGER NOT NULL, device_id INTEGER,
               channel INTEGER, command_id TEXT, source TEXT NOT NULL DEFAULT 'auto', reason TEXT NOT NULL DEFAULT '',
               started_at TEXT NOT NULL, stopped_at TEXT, planned_sec INTEGER NOT NULL DEFAULT 0, actual_sec INTEGER,
               moisture_before REAL, moisture_after REAL, effect_pp REAL, effect_low INTEGER NOT NULL DEFAULT 0,
               effect_finalized INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'active')"""
        )
        db.execSQL("CREATE INDEX idx_events_zone_started ON watering_events(zone_id, started_at)")
        db.execSQL("CREATE UNIQUE INDEX idx_active_event_zone ON watering_events(zone_id) WHERE stopped_at IS NULL")
        db.execSQL(
            """CREATE TABLE care_log (id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, title TEXT NOT NULL,
               plant_id TEXT, zone_id INTEGER, product TEXT NOT NULL DEFAULT '', note TEXT NOT NULL DEFAULT '', ts TEXT NOT NULL)"""
        )
        db.execSQL("CREATE INDEX idx_care_log_ts ON care_log(ts)")
        db.execSQL("CREATE TABLE weather_cache (key TEXT PRIMARY KEY, location_json TEXT NOT NULL, fetched_at TEXT NOT NULL, expires_at TEXT NOT NULL, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, ts TEXT NOT NULL, level TEXT NOT NULL DEFAULT 'info', category TEXT NOT NULL DEFAULT 'system', message TEXT NOT NULL, ref TEXT)")
        db.execSQL("CREATE INDEX idx_events_ts ON events(ts)")
        createRemindersSchema(db)
        createAgroSchema(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createRemindersSchema(db) // идемпотентно, без потери данных
        if (oldVersion < 3) createAgroSchema(db) // журнал агронома, идемпотентно
    }

    private fun createRemindersSchema(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS reminders (key TEXT PRIMARY KEY, kind TEXT NOT NULL, rule TEXT, target TEXT,
               plant_ids TEXT NOT NULL DEFAULT '[]', zone_id INTEGER, title TEXT NOT NULL, body TEXT NOT NULL DEFAULT '',
               local_date TEXT NOT NULL, notify_at TEXT NOT NULL, hour_notify_at TEXT NOT NULL, deadline_at TEXT NOT NULL,
               status TEXT NOT NULL DEFAULT 'pending', notified_first_at TEXT, notified_hour_at TEXT, notified_overdue_at TEXT,
               completed_at TEXT, created_at TEXT NOT NULL)"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_reminders_date_status ON reminders(local_date, status)")
    }
}

private fun Cursor.col(name: String): Int = getColumnIndexOrThrow(name)
private fun Cursor.int(name: String): Int = getInt(col(name))
private fun Cursor.intOrNull(name: String): Int? { val i = col(name); return if (isNull(i)) null else getInt(i) }
private fun Cursor.dbl(name: String): Double = getDouble(col(name))
private fun Cursor.dblOrNull(name: String): Double? { val i = col(name); return if (isNull(i)) null else getDouble(i) }
private fun Cursor.str(name: String): String = getString(col(name)) ?: ""
private fun Cursor.strOrNull(name: String): String? { val i = col(name); return if (isNull(i)) null else getString(i) }

/** Операции с БД. Потокобезопасность обеспечивается блокировкой Engine. */
class Store(context: Context, private val gson: Gson) {
    private val helper = Db(context)
    val db: SQLiteDatabase get() = helper.writableDatabase

    fun <T> transaction(block: () -> T): T {
        val d = db
        d.beginTransaction()
        try {
            val r = block()
            d.setTransactionSuccessful()
            return r
        } finally {
            d.endTransaction()
        }
    }

    // ---------- настройки ----------
    fun getSetting(key: String): String? {
        db.rawQuery("SELECT value FROM settings WHERE key = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setSetting(key: String, value: String) {
        val cv = ContentValues().apply { put("key", key); put("value", value) }
        db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteSetting(key: String) {
        db.delete("settings", "key = ?", arrayOf(key))
    }

    fun getLocation(): Location? {
        val raw = getSetting("location") ?: return null
        return try {
            gson.fromJson(raw, Location::class.java)
        } catch (e: Exception) {
            null
        }
    }

    fun setLocation(location: Location) = setSetting("location", gson.toJson(location))

    fun getConfig(): WateringConfig {
        val raw = getSetting("watering_config") ?: return WateringConfig()
        return try {
            gson.fromJson(raw, WateringConfig::class.java)
        } catch (e: Exception) {
            WateringConfig()
        }
    }

    fun setConfig(cfg: WateringConfig) = setSetting("watering_config", gson.toJson(cfg))

    // ---------- устройства ----------
    fun mapDevice(c: Cursor): Device = Device(
        id = c.int("id"), name = c.str("name"), kind = c.str("kind"), tokenHash = c.str("token_hash"),
        lastSeenAt = c.strOrNull("last_seen_at"), lastIp = c.strOrNull("last_ip"), firmware = c.strOrNull("firmware"),
        state = c.str("state"), createdAt = c.str("created_at"),
    )

    fun listDevices(): List<Device> {
        val out = ArrayList<Device>()
        db.rawQuery("SELECT * FROM devices ORDER BY id", null).use { c -> while (c.moveToNext()) out.add(mapDevice(c)) }
        return out
    }

    fun getDevice(id: Int?): Device? {
        if (id == null) return null
        db.rawQuery("SELECT * FROM devices WHERE id = ?", arrayOf(id.toString())).use { c ->
            return if (c.moveToFirst()) mapDevice(c) else null
        }
    }

    fun getDeviceByTokenHash(hash: String): Device? {
        db.rawQuery("SELECT * FROM devices WHERE token_hash = ?", arrayOf(hash)).use { c ->
            return if (c.moveToFirst()) mapDevice(c) else null
        }
    }

    fun insertDevice(name: String, kind: String, tokenHash: String, nowIso: String): Int {
        val cv = ContentValues().apply {
            put("name", name); put("kind", kind); put("token_hash", tokenHash); put("created_at", nowIso)
        }
        return db.insert("devices", null, cv).toInt()
    }

    fun updateDeviceToken(id: Int, tokenHash: String) {
        db.update("devices", ContentValues().apply { put("token_hash", tokenHash) }, "id = ?", arrayOf(id.toString()))
    }

    fun deleteDevice(id: Int) {
        db.delete("commands", "device_id = ?", arrayOf(id.toString()))
        db.delete("readings", "device_id = ?", arrayOf(id.toString()))
        db.update("zones", ContentValues().apply { putNull("device_id") }, "device_id = ?", arrayOf(id.toString()))
        db.delete("devices", "id = ?", arrayOf(id.toString()))
    }

    fun updateDeviceTelemetry(id: Int, lastSeenIso: String, ip: String?, firmware: String, stateJson: String) {
        val cv = ContentValues().apply {
            put("last_seen_at", lastSeenIso); put("last_ip", ip)
            if (firmware.isNotBlank()) put("firmware", firmware)
            put("state", stateJson)
        }
        db.update("devices", cv, "id = ?", arrayOf(id.toString()))
    }

    /** Отметка «устройство на связи» по status-сообщению (state не трогаем). */
    fun updateDeviceStatus(id: Int, lastSeenIso: String, ip: String?, firmware: String) {
        val cv = ContentValues().apply {
            put("last_seen_at", lastSeenIso); put("last_ip", ip)
            if (firmware.isNotBlank()) put("firmware", firmware)
        }
        db.update("devices", cv, "id = ?", arrayOf(id.toString()))
    }

    // ---------- зоны ----------
    fun mapZone(c: Cursor): Zone = Zone(
        id = c.int("id"), name = c.str("name"), deviceId = c.intOrNull("device_id"),
        relayChannel = c.int("relay_channel"), sensorChannel = c.int("sensor_channel"),
        moistureMin = c.dbl("moisture_min"), moistureTarget = c.dbl("moisture_target"),
        pulseSec = c.int("pulse_sec"), maxDailySec = c.int("max_daily_sec"),
        window1Start = c.str("window1_start"), window1End = c.str("window1_end"),
        window2Start = c.str("window2_start"), window2End = c.str("window2_end"),
        autoEnabled = c.int("auto_enabled") != 0, cropNote = c.str("crop_note"),
        sortOrder = c.int("sort_order"), createdAt = c.str("created_at"),
    )

    fun listZones(): List<Zone> {
        val out = ArrayList<Zone>()
        db.rawQuery("SELECT * FROM zones ORDER BY sort_order, id", null).use { c -> while (c.moveToNext()) out.add(mapZone(c)) }
        return out
    }

    fun getZone(id: Int?): Zone? {
        if (id == null) return null
        db.rawQuery("SELECT * FROM zones WHERE id = ?", arrayOf(id.toString())).use { c ->
            return if (c.moveToFirst()) mapZone(c) else null
        }
    }

    private fun zoneValues(z: Zone): ContentValues = ContentValues().apply {
        put("name", z.name)
        if (z.deviceId == null) putNull("device_id") else put("device_id", z.deviceId)
        put("relay_channel", z.relayChannel); put("sensor_channel", z.sensorChannel)
        put("moisture_min", z.moistureMin); put("moisture_target", z.moistureTarget)
        put("pulse_sec", z.pulseSec); put("max_daily_sec", z.maxDailySec)
        put("window1_start", z.window1Start); put("window1_end", z.window1End)
        put("window2_start", z.window2Start); put("window2_end", z.window2End)
        put("auto_enabled", if (z.autoEnabled) 1 else 0); put("crop_note", z.cropNote); put("sort_order", z.sortOrder)
    }

    fun insertZone(z: Zone): Int {
        val cv = zoneValues(z).apply { put("created_at", z.createdAt) }
        return db.insert("zones", null, cv).toInt()
    }

    fun updateZone(z: Zone) {
        db.update("zones", zoneValues(z), "id = ?", arrayOf(z.id.toString()))
    }

    fun deleteZone(id: Int) {
        db.update("garden_plants", ContentValues().apply { putNull("zone_id") }, "zone_id = ?", arrayOf(id.toString()))
        db.delete("watering_events", "zone_id = ?", arrayOf(id.toString()))
        db.delete("zones", "id = ?", arrayOf(id.toString()))
    }

    // ---------- растения сада ----------
    fun mapGarden(c: Cursor): GardenPlant = GardenPlant(
        id = c.int("id"), plantId = c.str("plant_id"), zoneId = c.intOrNull("zone_id"), nickname = c.str("nickname"),
        plantedOn = c.strOrNull("planted_on"), quantity = c.int("quantity"), notes = c.str("notes"),
        createdAt = c.str("created_at"), zoneName = c.strOrNull("zone_name"),
    )

    fun listGarden(): List<GardenPlant> {
        val out = ArrayList<GardenPlant>()
        db.rawQuery(
            "SELECT gp.*, z.name AS zone_name FROM garden_plants gp LEFT JOIN zones z ON z.id = gp.zone_id ORDER BY gp.id", null
        ).use { c -> while (c.moveToNext()) out.add(mapGarden(c)) }
        return out
    }

    fun getGarden(id: Int): GardenPlant? {
        db.rawQuery(
            "SELECT gp.*, z.name AS zone_name FROM garden_plants gp LEFT JOIN zones z ON z.id = gp.zone_id WHERE gp.id = ?",
            arrayOf(id.toString()),
        ).use { c -> return if (c.moveToFirst()) mapGarden(c) else null }
    }

    fun insertGarden(plantId: String, zoneId: Int?, nickname: String, plantedOn: String?, quantity: Int, notes: String, nowIso: String): Int {
        val cv = ContentValues().apply {
            put("plant_id", plantId)
            if (zoneId == null) putNull("zone_id") else put("zone_id", zoneId)
            put("nickname", nickname)
            if (plantedOn == null) putNull("planted_on") else put("planted_on", plantedOn)
            put("quantity", quantity); put("notes", notes); put("created_at", nowIso)
        }
        return db.insert("garden_plants", null, cv).toInt()
    }

    fun updateGarden(it: GardenPlant) {
        val cv = ContentValues().apply {
            if (it.zoneId == null) putNull("zone_id") else put("zone_id", it.zoneId)
            put("nickname", it.nickname)
            if (it.plantedOn == null) putNull("planted_on") else put("planted_on", it.plantedOn)
            put("quantity", it.quantity); put("notes", it.notes)
        }
        db.update("garden_plants", cv, "id = ?", arrayOf(it.id.toString()))
    }

    fun deleteGarden(id: Int) {
        db.delete("garden_plants", "id = ?", arrayOf(id.toString()))
    }

    // ---------- показания ----------
    fun insertReading(deviceId: Int, ch: Int, type: String, value: Double, ts: String) {
        val cv = ContentValues().apply {
            put("device_id", deviceId); put("ch", ch); put("type", type); put("value", value); put("ts", ts)
        }
        db.insert("readings", null, cv)
    }

    fun latestReading(deviceId: Int?, ch: Int?, type: String): Reading? {
        if (deviceId == null || ch == null) return null
        db.rawQuery(
            "SELECT value, ts FROM readings WHERE device_id = ? AND ch = ? AND type = ? ORDER BY ts DESC, id DESC LIMIT 1",
            arrayOf(deviceId.toString(), ch.toString(), type),
        ).use { c ->
            return if (c.moveToFirst()) Reading(c.getDouble(0), c.getString(1)) else null
        }
    }

    fun cleanupReadings(beforeIso: String) {
        db.delete("readings", "ts < ?", arrayOf(beforeIso))
    }

    // ---------- команды ----------
    fun mapCommand(c: Cursor): Command = Command(
        id = c.str("id"), deviceId = c.int("device_id"), type = c.str("type"), payload = c.str("payload"),
        status = c.str("status"), source = c.str("source"), zoneId = c.intOrNull("zone_id"), idemKey = c.strOrNull("idem_key"),
        createdAt = c.str("created_at"), sentAt = c.strOrNull("sent_at"), ackedAt = c.strOrNull("acked_at"),
        expiresAt = c.strOrNull("expires_at"), result = c.strOrNull("result"), error = c.strOrNull("error"),
    )

    fun getCommand(id: String): Command? {
        db.rawQuery("SELECT * FROM commands WHERE id = ?", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) mapCommand(c) else null
        }
    }

    fun getCommandByDevice(deviceId: Int, id: String): Command? {
        db.rawQuery("SELECT * FROM commands WHERE id = ? AND device_id = ?", arrayOf(id, deviceId.toString())).use { c ->
            return if (c.moveToFirst()) mapCommand(c) else null
        }
    }

    fun getCommandByIdem(key: String): Command? {
        db.rawQuery("SELECT * FROM commands WHERE idem_key = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) mapCommand(c) else null
        }
    }

    fun insertCommand(cmd: Command): Boolean {
        val cv = ContentValues().apply {
            put("id", cmd.id); put("device_id", cmd.deviceId); put("type", cmd.type); put("payload", cmd.payload)
            put("status", cmd.status); put("source", cmd.source)
            if (cmd.zoneId == null) putNull("zone_id") else put("zone_id", cmd.zoneId)
            if (cmd.idemKey == null) putNull("idem_key") else put("idem_key", cmd.idemKey)
            put("created_at", cmd.createdAt)
            if (cmd.expiresAt == null) putNull("expires_at") else put("expires_at", cmd.expiresAt)
        }
        return db.insertWithOnConflict("commands", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    fun updateCommandStatus(id: String, status: String, nowIso: String, result: String? = null, error: String? = null) {
        val cv = ContentValues().apply {
            put("status", status); put("acked_at", nowIso)
            if (result != null) put("result", result)
            if (error != null) put("error", error)
        }
        db.update("commands", cv, "id = ?", arrayOf(id))
    }

    fun markCommandSent(id: String, nowIso: String) {
        db.update("commands", ContentValues().apply { put("status", "sent"); put("sent_at", nowIso) }, "id = ? AND status = 'pending'", arrayOf(id))
    }

    fun updateCommandExpired(id: String, nowIso: String) {
        db.update("commands", ContentValues().apply { put("status", "expired"); put("acked_at", nowIso) }, "id = ? AND status IN ('pending','sent')", arrayOf(id))
    }

    fun cancelPendingWaterOnForZone(zoneId: Int, nowIso: String): Int {
        val cv = ContentValues().apply { put("status", "cancelled"); put("acked_at", nowIso); put("error", "Отменена пользователем") }
        return db.update("commands", cv, "zone_id = ? AND type = 'water_on' AND status IN ('pending','sent')", arrayOf(zoneId.toString()))
    }

    fun cancelPendingWaterOnForDevice(deviceId: Int, nowIso: String): Int {
        val cv = ContentValues().apply { put("status", "cancelled"); put("acked_at", nowIso); put("error", "Отменена пользователем") }
        return db.update("commands", cv, "device_id = ? AND type = 'water_on' AND status IN ('pending','sent')", arrayOf(deviceId.toString()))
    }

    fun commandsToExpire(nowIso: String): List<String> {
        val out = ArrayList<String>()
        db.rawQuery("SELECT id FROM commands WHERE status IN ('pending','sent') AND expires_at IS NOT NULL AND expires_at < ?", arrayOf(nowIso)).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun commandsForDeviceDelivery(deviceId: Int): List<Command> {
        val out = ArrayList<Command>()
        db.rawQuery(
            "SELECT * FROM commands WHERE device_id = ? AND (status = 'pending' OR (status = 'sent' AND type IN ('water_off','stop_all'))) ORDER BY created_at ASC, id ASC",
            arrayOf(deviceId.toString()),
        ).use { c -> while (c.moveToNext()) out.add(mapCommand(c)) }
        return out
    }

    /** Отправленные, но не подтверждённые water_on (для ограниченного повтора в MQTT-ретрансляторе). */
    fun sentWaterOnCommands(deviceId: Int): List<Command> {
        val out = ArrayList<Command>()
        db.rawQuery(
            "SELECT * FROM commands WHERE device_id = ? AND type = 'water_on' AND status = 'sent' ORDER BY created_at ASC, id ASC",
            arrayOf(deviceId.toString()),
        ).use { c -> while (c.moveToNext()) out.add(mapCommand(c)) }
        return out
    }

    fun hasOpenStopCommand(deviceId: Int): Boolean {
        db.rawQuery("SELECT id FROM commands WHERE device_id = ? AND type IN ('water_off','stop_all') AND status IN ('pending','sent') LIMIT 1", arrayOf(deviceId.toString())).use { c ->
            return c.moveToFirst()
        }
    }

    fun pendingWaterOnForZone(zoneId: Int): Command? {
        db.rawQuery("SELECT * FROM commands WHERE zone_id = ? AND type = 'water_on' AND status IN ('pending','sent') ORDER BY created_at DESC LIMIT 1", arrayOf(zoneId.toString())).use { c ->
            return if (c.moveToFirst()) mapCommand(c) else null
        }
    }

    fun listCommandsLog(limit: Int): List<JsonObject> {
        // возвращает команды с полем zone_name (для API)
        val out = ArrayList<JsonObject>()
        db.rawQuery(
            "SELECT c.*, z.name AS zone_name FROM commands c LEFT JOIN zones z ON z.id = c.zone_id ORDER BY c.created_at DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val cmd = mapCommand(c)
                val o = gson.toJsonTree(cmd).asJsonObject
                o.add("payload", parseJsonSafe(cmd.payload))
                if (cmd.result != null) o.add("result", parseJsonSafe(cmd.result)) else o.add("result", null)
                o.addProperty("zone_name", c.strOrNull("zone_name"))
                out.add(o)
            }
        }
        return out
    }

    // ---------- события полива ----------
    fun mapEvent(c: Cursor): WateringEvent = WateringEvent(
        id = c.int("id"), zoneId = c.int("zone_id"), deviceId = c.intOrNull("device_id"), channel = c.intOrNull("channel"),
        commandId = c.strOrNull("command_id"), source = c.str("source"), reason = c.str("reason"),
        startedAt = c.str("started_at"), stoppedAt = c.strOrNull("stopped_at"), plannedSec = c.int("planned_sec"),
        actualSec = c.intOrNull("actual_sec"), moistureBefore = c.dblOrNull("moisture_before"),
        moistureAfter = c.dblOrNull("moisture_after"), effectPp = c.dblOrNull("effect_pp"),
        effectLow = c.int("effect_low"), effectFinalized = c.int("effect_finalized"), status = c.str("status"),
    )

    fun getActiveEventForZone(zoneId: Int): WateringEvent? {
        db.rawQuery("SELECT * FROM watering_events WHERE zone_id = ? AND stopped_at IS NULL ORDER BY id DESC LIMIT 1", arrayOf(zoneId.toString())).use { c ->
            return if (c.moveToFirst()) mapEvent(c) else null
        }
    }

    fun recentFinishedEvents(zoneId: Int, limit: Int): List<WateringEvent> {
        val out = ArrayList<WateringEvent>()
        db.rawQuery(
            "SELECT * FROM watering_events WHERE zone_id = ? AND stopped_at IS NOT NULL ORDER BY started_at DESC, id DESC LIMIT ?",
            arrayOf(zoneId.toString(), limit.toString()),
        ).use { c -> while (c.moveToNext()) out.add(mapEvent(c)) }
        return out
    }

    fun eventsForZoneForBudget(zoneId: Int, dayStartIso: String, dayEndIso: String): List<WateringEvent> {
        val out = ArrayList<WateringEvent>()
        db.rawQuery(
            "SELECT * FROM watering_events WHERE zone_id = ? AND source = 'auto' AND started_at >= ? AND started_at < ?",
            arrayOf(zoneId.toString(), dayStartIso, dayEndIso),
        ).use { c -> while (c.moveToNext()) out.add(mapEvent(c)) }
        return out
    }

    fun activeEventsWithZone(): List<Pair<WateringEvent, Zone>> {
        val out = ArrayList<Pair<WateringEvent, Zone>>()
        db.rawQuery(
            "SELECT e.*, z.id AS z_id, z.name AS z_name, z.device_id AS z_device_id, z.relay_channel AS z_relay, z.sensor_channel AS z_sensor, z.created_at AS z_created_at FROM watering_events e JOIN zones z ON z.id = e.zone_id WHERE e.stopped_at IS NULL",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val ev = mapEvent(c)
                val zone = Zone(
                    id = c.int("z_id"), name = c.str("z_name"), deviceId = c.intOrNull("z_device_id"),
                    relayChannel = c.int("z_relay"), sensorChannel = c.int("z_sensor"), createdAt = c.str("z_created_at"),
                )
                out.add(ev to zone)
            }
        }
        return out
    }

    fun insertEvent(zoneId: Int, deviceId: Int?, channel: Int?, commandId: String?, source: String, reason: String,
                    startedAt: String, plannedSec: Int, moistureBefore: Double?, status: String = "active"): Int {
        val cv = ContentValues().apply {
            put("zone_id", zoneId)
            if (deviceId == null) putNull("device_id") else put("device_id", deviceId)
            if (channel == null) putNull("channel") else put("channel", channel)
            if (commandId == null) putNull("command_id") else put("command_id", commandId)
            put("source", source); put("reason", reason); put("started_at", startedAt)
            put("planned_sec", plannedSec)
            if (moistureBefore == null) putNull("moisture_before") else put("moisture_before", moistureBefore)
            put("status", status)
        }
        return try {
            db.insert("watering_events", null, cv).toInt()
        } catch (e: Exception) {
            -1
        }
    }

    fun finishEvent(id: Int, stoppedAt: String, actualSec: Int, moistureAfter: Double?, status: String) {
        val cv = ContentValues().apply {
            put("stopped_at", stoppedAt); put("actual_sec", actualSec)
            if (moistureAfter == null) putNull("moisture_after") else put("moisture_after", moistureAfter)
            put("status", status); put("effect_finalized", 0)
        }
        db.update("watering_events", cv, "id = ? AND stopped_at IS NULL", arrayOf(id.toString()))
    }

    fun updateEventEffect(id: Int, moistureAfter: Double, effectPp: Double?, effectLow: Int) {
        val cv = ContentValues().apply {
            put("moisture_after", moistureAfter); put("effect_finalized", 1); put("effect_low", effectLow)
            if (effectPp == null) putNull("effect_pp") else put("effect_pp", effectPp)
        }
        db.update("watering_events", cv, "id = ?", arrayOf(id.toString()))
    }

    fun eventsWithZoneNames(limit: Int): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        db.rawQuery(
            "SELECT e.*, z.name AS zone_name FROM watering_events e LEFT JOIN zones z ON z.id = e.zone_id ORDER BY e.started_at DESC, e.id DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val e = mapEvent(c)
                val o = gson.toJsonTree(e).asJsonObject
                o.addProperty("zone_name", c.strOrNull("zone_name"))
                out.add(o)
            }
        }
        return out
    }

    // ---------- журнал ухода ----------
    fun mapCare(c: Cursor): CareEntry = CareEntry(
        id = c.int("id"), kind = c.str("kind"), title = c.str("title"), plantId = c.strOrNull("plant_id"),
        zoneId = c.intOrNull("zone_id"), product = c.str("product"), note = c.str("note"), ts = c.str("ts"),
    )

    fun insertCare(kind: String, title: String, plantId: String?, zoneId: Int?, product: String, note: String, ts: String): Int {
        val cv = ContentValues().apply {
            put("kind", kind); put("title", title)
            if (plantId == null) putNull("plant_id") else put("plant_id", plantId)
            if (zoneId == null) putNull("zone_id") else put("zone_id", zoneId)
            put("product", product); put("note", note); put("ts", ts)
        }
        return db.insert("care_log", null, cv).toInt()
    }

    fun getCare(id: Int): CareEntry? {
        db.rawQuery("SELECT * FROM care_log WHERE id = ?", arrayOf(id.toString())).use { c ->
            return if (c.moveToFirst()) mapCare(c) else null
        }
    }

    fun listCare(limit: Int, sinceIso: String? = null): List<CareEntry> {
        val out = ArrayList<CareEntry>()
        val sql = if (sinceIso != null) "SELECT * FROM care_log WHERE ts >= ? ORDER BY ts DESC, id DESC LIMIT ?"
        else "SELECT * FROM care_log ORDER BY ts DESC, id DESC LIMIT ?"
        val args = if (sinceIso != null) arrayOf(sinceIso, limit.toString()) else arrayOf(limit.toString())
        db.rawQuery(sql, args).use { c -> while (c.moveToNext()) out.add(mapCare(c)) }
        return out
    }

    fun deleteCare(id: Int) {
        db.delete("care_log", "id = ?", arrayOf(id.toString()))
    }

    // ---------- системные события ----------
    fun logEvent(ts: String, category: String, message: String, level: String = "info", ref: String? = null) {
        val cv = ContentValues().apply {
            put("ts", ts); put("level", level); put("category", category); put("message", message)
            if (ref == null) putNull("ref") else put("ref", ref)
        }
        db.insert("events", null, cv)
    }

    fun listEvents(limit: Int): List<SystemEvent> {
        val out = ArrayList<SystemEvent>()
        db.rawQuery("SELECT * FROM events ORDER BY id DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) {
                out.add(SystemEvent(c.int("id"), c.str("ts"), c.str("level"), c.str("category"), c.str("message"), c.strOrNull("ref")))
            }
        }
        return out
    }

    fun lastDeviceEvent(deviceId: Int): SystemEvent? {
        db.rawQuery("SELECT * FROM events WHERE category = 'device' AND ref = ? ORDER BY id DESC LIMIT 1", arrayOf(deviceId.toString())).use { c ->
            return if (c.moveToFirst()) SystemEvent(c.int("id"), c.str("ts"), c.str("level"), c.str("category"), c.str("message"), c.strOrNull("ref")) else null
        }
    }

    // ---------- кеш погоды ----------
    fun readWeatherCache(key: String): JsonObject? {
        db.rawQuery("SELECT fetched_at, expires_at, payload FROM weather_cache WHERE key = ?", arrayOf(key)).use { c ->
            if (!c.moveToFirst()) return null
            return try {
                val payload = JsonParser.parseString(c.getString(2)).asJsonObject
                payload.addProperty("fetched_at", c.getString(0))
                payload.addProperty("expires_at", c.getString(1))
                payload
            } catch (e: Exception) {
                null
            }
        }
    }

    fun writeWeatherCache(key: String, locationJson: String, fetchedAt: String, expiresAt: String, payloadJson: String) {
        val cv = ContentValues().apply {
            put("key", key); put("location_json", locationJson); put("fetched_at", fetchedAt)
            put("expires_at", expiresAt); put("payload", payloadJson)
        }
        db.insertWithOnConflict("weather_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // ---------- напоминания ----------
    private fun mapReminder(c: Cursor): ReminderRow {
        val pids: List<String> = try {
            val el = parseJsonSafe(c.str("plant_ids"))
            if (el.isJsonArray) el.asJsonArray.mapNotNull { if (it.isJsonPrimitive) it.asString else null } else emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        return ReminderRow(
            key = c.str("key"), kind = c.str("kind"), rule = c.strOrNull("rule"), target = c.strOrNull("target"),
            plantIds = pids, zoneId = c.intOrNull("zone_id"), title = c.str("title"), body = c.str("body"),
            localDate = c.str("local_date"), notifyAt = c.str("notify_at"), hourNotifyAt = c.str("hour_notify_at"),
            deadlineAt = c.str("deadline_at"), status = c.str("status"),
            notifiedFirstAt = c.strOrNull("notified_first_at"), notifiedHourAt = c.strOrNull("notified_hour_at"),
            notifiedOverdueAt = c.strOrNull("notified_overdue_at"), completedAt = c.strOrNull("completed_at"),
            createdAt = c.str("created_at"),
        )
    }

    /** Вставка новой задачи; существующий ключ не пересоздаётся и не реактивируется. */
    fun insertReminderIfAbsent(task: ReminderTask, createdAt: String): Boolean {
        val cv = ContentValues().apply {
            put("key", task.key); put("kind", task.kind); put("rule", task.rule); put("target", task.target)
            put("plant_ids", gson.toJson(task.plantIds)); if (task.zoneId != null) put("zone_id", task.zoneId) else putNull("zone_id")
            put("title", task.title); put("body", task.body); put("local_date", task.localDate)
            put("notify_at", task.notifyAt.toString()); put("hour_notify_at", task.hourNotifyAt.toString())
            put("deadline_at", task.deadlineAt.toString()); put("status", "pending"); put("created_at", createdAt)
        }
        return db.insertWithOnConflict("reminders", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    /** Отладочная вставка/замена строки (debug-сидер). */
    fun upsertReminder(task: ReminderTask, createdAt: String): Boolean {
        val cv = ContentValues().apply {
            put("key", task.key); put("kind", task.kind); put("rule", task.rule); put("target", task.target)
            put("plant_ids", gson.toJson(task.plantIds)); if (task.zoneId != null) put("zone_id", task.zoneId) else putNull("zone_id")
            put("title", task.title); put("body", task.body); put("local_date", task.localDate)
            put("notify_at", task.notifyAt.toString()); put("hour_notify_at", task.hourNotifyAt.toString())
            put("deadline_at", task.deadlineAt.toString()); put("status", "pending"); put("created_at", createdAt)
            putNull("notified_first_at"); putNull("notified_hour_at"); putNull("notified_overdue_at"); putNull("completed_at")
        }
        return db.insertWithOnConflict("reminders", null, cv, SQLiteDatabase.CONFLICT_REPLACE) != -1L
    }

    fun listReminders(localDate: String): List<ReminderRow> {
        val out = ArrayList<ReminderRow>()
        db.rawQuery(
            "SELECT * FROM reminders WHERE local_date = ? AND status != 'canceled' ORDER BY CASE status WHEN 'pending' THEN 0 ELSE 1 END, deadline_at ASC, created_at ASC, key ASC",
            arrayOf(localDate),
        ).use { c ->
            while (c.moveToNext()) out.add(mapReminder(c))
        }
        return out
    }

    /** Все строки с выставленным хотя бы одним флагом уведомления (для отмены при выключении напоминаний). */
    fun listNotifiedReminderKeys(): List<String> {
        val out = ArrayList<String>()
        db.rawQuery(
            "SELECT key FROM reminders WHERE notified_first_at IS NOT NULL OR notified_hour_at IS NOT NULL OR notified_overdue_at IS NOT NULL",
            emptyArray(),
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun getReminder(key: String): ReminderRow? {
        db.rawQuery("SELECT * FROM reminders WHERE key = ?", arrayOf(key)).use { c ->
            if (!c.moveToFirst()) return null
            return mapReminder(c)
        }
    }

    /** stage: "first" | "hour" | "overdue". Возвращает число изменённых строк. */
    fun setReminderStage(key: String, stage: String, ts: String): Int {
        val col = when (stage) {
            "first" -> "notified_first_at"
            "hour" -> "notified_hour_at"
            "overdue" -> "notified_overdue_at"
            else -> return 0
        }
        val cv = ContentValues().apply { put(col, ts) }
        return db.update("reminders", cv, "key = ? AND status = 'pending'", arrayOf(key))
    }

    /** Первое уведомление не отправляли, но отправили «через час»: помечаем оба флага. */
    fun setReminderNotifiedBoth(key: String, ts: String): Int {
        val cv = ContentValues().apply { put("notified_first_at", ts); put("notified_hour_at", ts) }
        return db.update("reminders", cv, "key = ? AND status = 'pending'", arrayOf(key))
    }

    fun completeReminder(key: String, ts: String): Int {
        val cv = ContentValues().apply { put("status", "completed"); put("completed_at", ts) }
        return db.update("reminders", cv, "key = ? AND status = 'pending'", arrayOf(key))
    }

    /** Вернуть в pending ранее отменённую и ни разу не отправленную задачу, если её ключ снова среди кандидатов. */
    fun reopenReminderIfUnsent(key: String): Int {
        val cv = ContentValues().apply { put("status", "pending") }
        return db.update(
            "reminders", cv,
            "key = ? AND status = 'canceled' AND notified_first_at IS NULL AND notified_hour_at IS NULL AND notified_overdue_at IS NULL",
            arrayOf(key),
        )
    }

    /** Pending-задачи за прошлые локальные дни (для отмены уведомлений после полуночи). */
    fun listPendingRemindersBefore(localDate: String): List<ReminderRow> {
        val out = ArrayList<ReminderRow>()
        db.rawQuery(
            "SELECT * FROM reminders WHERE status = 'pending' AND local_date < ?",
            arrayOf(localDate),
        ).use { c ->
            while (c.moveToNext()) out.add(mapReminder(c))
        }
        return out
    }

    /** Отмена только неотправленной pending-задачи (кандидат пропал). */
    fun cancelReminderIfUnsent(key: String): Int {
        val cv = ContentValues().apply { put("status", "canceled") }
        return db.update(
            "reminders", cv,
            "key = ? AND status = 'pending' AND notified_first_at IS NULL AND notified_hour_at IS NULL AND notified_overdue_at IS NULL",
            arrayOf(key),
        )
    }

    fun listReminderKeysByPrefix(prefix: String): List<String> {
        val out = ArrayList<String>()
        db.rawQuery("SELECT key FROM reminders WHERE key LIKE ?", arrayOf(prefix + "%")).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun deleteRemindersByPrefix(prefix: String): Int = db.delete("reminders", "key LIKE ?", arrayOf(prefix + "%"))

    fun cancelReminder(key: String): Int {
        val cv = ContentValues().apply { put("status", "canceled") }
        return db.update("reminders", cv, "key = ? AND status = 'pending'", arrayOf(key))
    }

    companion object {
        fun parseJsonSafe(raw: String?): com.google.gson.JsonElement {
            return try {
                JsonParser.parseString(raw ?: "{}")
            } catch (e: Exception) {
                JsonObject()
            }
        }

        fun randomToken(prefix: String = "sdk_"): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return prefix + android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        }

        fun sha256Hex(value: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            return md.digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        fun newCommandId(): String = UUID.randomUUID().toString().replace("-", "")
    }
}
