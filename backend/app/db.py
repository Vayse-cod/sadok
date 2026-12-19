"""SQLite-хранилище: подключение, схема, настройки по умолчанию."""
from __future__ import annotations

import json
import sqlite3
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

DEFAULT_LOCATION_TZ = "Europe/Moscow"

# Конфигурация автоматики по умолчанию (глобальная).
DEFAULT_WATERING_CONFIG: dict[str, Any] = {
    "enabled": True,                 # глобальный тумблер автоматического полива
    "min_interval_min": 60,          # минимальный интервал между автополивами зоны, мин
    "settle_min": 15,                # ожидание отклика влажности после полива, мин
    "sensor_max_age_min": 45,        # насколько свежим должен быть замер влажности, мин
    "rain_lookahead_hours": 12,      # горизонт проверки дождя, ч
    "rain_mm_threshold": 5.0,        # ожидаемые осадки, при которых полив отменяется, мм
    "rain_prob_threshold": 60,       # вероятность осадков (%), при которой полив отменяется
    "command_ttl_sec": 120,          # срок жизни команды water_on, с
    "online_timeout_sec": 120,       # устройство считается онлайн, если выходило на связь не позднее, с
    "max_manual_sec": 1800,          # максимальный ручной полив, с
    "device_max_sec": 1800,          # максимальный непрерывный полив, с (ограничение прошивки)
    "keep_readings_days": 14,
}

# Значения зоны по умолчанию (при создании зоны).
DEFAULT_ZONE = {
    "relay_channel": 1,
    "sensor_channel": 1,
    "moisture_min": 30.0,
    "moisture_target": 45.0,
    "pulse_sec": 90,
    "max_daily_sec": 600,
    "window1_start": "06:00",
    "window1_end": "09:00",
    "window2_start": "18:00",
    "window2_end": "21:00",
    "auto_enabled": 1,
    "crop_note": "",
}

SCHEMA = """
CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS devices (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'esp32',
    token_hash TEXT NOT NULL UNIQUE,
    last_seen_at TEXT,
    last_ip TEXT,
    firmware TEXT,
    state TEXT NOT NULL DEFAULT '{}',
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS zones (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    device_id INTEGER REFERENCES devices(id) ON DELETE SET NULL,
    relay_channel INTEGER NOT NULL DEFAULT 1,
    sensor_channel INTEGER NOT NULL DEFAULT 1,
    moisture_min REAL NOT NULL DEFAULT 30,
    moisture_target REAL NOT NULL DEFAULT 45,
    pulse_sec INTEGER NOT NULL DEFAULT 90,
    max_daily_sec INTEGER NOT NULL DEFAULT 600,
    window1_start TEXT NOT NULL DEFAULT '06:00',
    window1_end TEXT NOT NULL DEFAULT '09:00',
    window2_start TEXT NOT NULL DEFAULT '18:00',
    window2_end TEXT NOT NULL DEFAULT '21:00',
    auto_enabled INTEGER NOT NULL DEFAULT 1,
    crop_note TEXT NOT NULL DEFAULT '',
    sort_order INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS garden_plants (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    plant_id TEXT NOT NULL,
    zone_id INTEGER REFERENCES zones(id) ON DELETE SET NULL,
    nickname TEXT NOT NULL DEFAULT '',
    planted_on TEXT,
    quantity INTEGER NOT NULL DEFAULT 1,
    notes TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS readings (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    ch INTEGER NOT NULL,
    type TEXT NOT NULL,
    value REAL NOT NULL,
    ts TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_readings_lookup ON readings(device_id, ch, type, ts);
CREATE INDEX IF NOT EXISTS idx_readings_ts ON readings(ts);

CREATE TABLE IF NOT EXISTS commands (
    id TEXT PRIMARY KEY,
    device_id INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    type TEXT NOT NULL,
    payload TEXT NOT NULL DEFAULT '{}',
    status TEXT NOT NULL DEFAULT 'pending',
    source TEXT NOT NULL DEFAULT 'auto',
    zone_id INTEGER,
    idem_key TEXT UNIQUE,
    created_at TEXT NOT NULL,
    sent_at TEXT,
    acked_at TEXT,
    expires_at TEXT,
    result TEXT,
    error TEXT
);
CREATE INDEX IF NOT EXISTS idx_commands_device_status ON commands(device_id, status);

CREATE TABLE IF NOT EXISTS watering_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    zone_id INTEGER NOT NULL REFERENCES zones(id) ON DELETE CASCADE,
    device_id INTEGER,
    channel INTEGER,
    command_id TEXT,
    source TEXT NOT NULL DEFAULT 'auto',
    reason TEXT NOT NULL DEFAULT '',
    started_at TEXT NOT NULL,
    stopped_at TEXT,
    planned_sec INTEGER NOT NULL DEFAULT 0,
    actual_sec INTEGER,
    moisture_before REAL,
    moisture_after REAL,
    effect_pp REAL,
    effect_low INTEGER NOT NULL DEFAULT 0,
    effect_finalized INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL DEFAULT 'active'
);
CREATE INDEX IF NOT EXISTS idx_events_zone_started ON watering_events(zone_id, started_at);
CREATE UNIQUE INDEX IF NOT EXISTS idx_active_event_zone ON watering_events(zone_id) WHERE stopped_at IS NULL;

CREATE TABLE IF NOT EXISTS care_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    kind TEXT NOT NULL,
    title TEXT NOT NULL,
    plant_id TEXT,
    zone_id INTEGER,
    product TEXT NOT NULL DEFAULT '',
    note TEXT NOT NULL DEFAULT '',
    ts TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_care_log_ts ON care_log(ts);

CREATE TABLE IF NOT EXISTS weather_cache (
    key TEXT PRIMARY KEY,
    location_json TEXT NOT NULL,
    fetched_at TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    payload TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS sessions (
    token_hash TEXT PRIMARY KEY,
    created_at TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    csrf TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts TEXT NOT NULL,
    level TEXT NOT NULL DEFAULT 'info',
    category TEXT NOT NULL DEFAULT 'system',
    message TEXT NOT NULL,
    ref TEXT
);
CREATE INDEX IF NOT EXISTS idx_events_ts ON events(ts);
"""


# ---------- время ----------

def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def iso(dt: datetime) -> str:
    """ISO-8601 в UTC с секундами — единый формат хранения времени."""
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc).isoformat(timespec="seconds")


def parse_dt(value: str | datetime | None) -> datetime | None:
    if value is None:
        return None
    if isinstance(value, datetime):
        dt = value
    else:
        dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt


# ---------- подключение ----------

def connect(db_path: str | Path) -> sqlite3.Connection:
    conn = sqlite3.connect(str(db_path), timeout=15, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON")
    conn.execute("PRAGMA busy_timeout = 15000")
    return conn


def init_db(db_path: str | Path) -> None:
    path = Path(db_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = connect(path)
    try:
        conn.executescript(SCHEMA)
        conn.commit()
    finally:
        conn.close()


# ---------- настройки (key/value JSON) ----------

def get_setting(conn: sqlite3.Connection, key: str, default: Any = None) -> Any:
    row = conn.execute("SELECT value FROM settings WHERE key = ?", (key,)).fetchone()
    if row is None:
        return default
    try:
        return json.loads(row["value"])
    except (TypeError, ValueError):
        return default


def set_setting(conn: sqlite3.Connection, key: str, value: Any) -> None:
    conn.execute(
        "INSERT INTO settings(key, value) VALUES(?, ?) "
        "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        (key, json.dumps(value, ensure_ascii=False)),
    )


def get_location(conn: sqlite3.Connection) -> dict[str, Any] | None:
    loc = get_setting(conn, "location")
    if not loc or "lat" not in loc or "lon" not in loc:
        return None
    loc.setdefault("timezone", DEFAULT_LOCATION_TZ)
    loc.setdefault("name", "Мой сад")
    return loc


def get_watering_config(conn: sqlite3.Connection) -> dict[str, Any]:
    cfg = dict(DEFAULT_WATERING_CONFIG)
    stored = get_setting(conn, "watering_config") or {}
    if isinstance(stored, dict):
        cfg.update({k: v for k, v in stored.items() if k in DEFAULT_WATERING_CONFIG})
    return cfg


def weather_cache_key(location: dict[str, Any]) -> str:
    return f"{round(float(location['lat']), 4)},{round(float(location['lon']), 4)}"


def log_event(conn: sqlite3.Connection, ts: datetime, category: str, message: str,
              level: str = "info", ref: str | None = None) -> None:
    conn.execute(
        "INSERT INTO events(ts, level, category, message, ref) VALUES(?,?,?,?,?)",
        (iso(ts), level, category, message, ref),
    )


def rows_to_dicts(rows: list[sqlite3.Row]) -> list[dict[str, Any]]:
    return [dict(r) for r in rows]
