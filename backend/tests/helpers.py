"""Вспомогательные функции тестов: синтетическая погода, сиды, профили растений."""
from __future__ import annotations

import copy
import math
from datetime import datetime, timedelta, timezone
from typing import Any
from zoneinfo import ZoneInfo

from app import db, weather as weather_mod
from app.db import iso

MSK = ZoneInfo("Europe/Moscow")
SUMMER_NOW = datetime(2026, 6, 15, 3, 30, tzinfo=timezone.utc)  # 06:30 МСК, утреннее окно полива
EVENING_NOW = datetime(2026, 6, 15, 15, 0, tzinfo=timezone.utc)  # 18:00 МСК


def make_weather(now_utc: datetime, *, tmin: float = 15.0, tmax: float = 26.0,
                 humidity: float = 65.0, wind: float = 2.0,
                 hour_overrides: dict[int, dict[str, Any]] | None = None,
                 current: dict[str, Any] | None = None, hours: int = 168,
                 tz_name: str = "Europe/Moscow", rain_all_prob: float = 5.0) -> dict[str, Any]:
    """Синтетический нормализованный прогноз. Ключ hour_overrides — смещение в часах
    от текущего часового слота (0 = текущий час, 12 = +12 часов и т.д.)."""
    tz = ZoneInfo(tz_name)
    base_local = now_utc.astimezone(tz)
    base_bucket = base_local.replace(minute=0, second=0, microsecond=0)
    start = base_bucket - timedelta(hours=2)
    hourly: list[dict[str, Any]] = []
    for i in range(hours + 2):
        t = start + timedelta(hours=i)
        offset = i - 2
        hh = t.hour
        curve = math.sin(math.pi * (hh - 7) / 16.0) if 7 <= hh <= 23 else 0.0
        curve = max(0.0, curve)
        temp = round(tmin + (tmax - tmin) * curve, 1)
        hum = humidity + (15.0 if curve == 0 else 0.0)
        item: dict[str, Any] = {
            "time": t.strftime("%Y-%m-%dT%H:%M"),
            "temperature_2m": temp,
            "humidity": min(100.0, hum),
            "precip_prob": rain_all_prob,
            "precip": 0.0,
            "wind_speed": wind,
            "cloud_cover": 30.0,
            "weather_code": 1 if curve > 0.5 else 2,
            "is_day": 1 if 5 <= hh < 21 else 0,
            "et0": round(0.25 * curve, 2),
        }
        if hour_overrides and offset in hour_overrides:
            item.update(hour_overrides[offset])
        hourly.append(item)

    now_bucket = hourly[2]
    cur = {
        "time": now_bucket["time"],
        "temperature": now_bucket["temperature_2m"],
        "feels_like": now_bucket["temperature_2m"],
        "humidity": now_bucket["humidity"],
        "precipitation": now_bucket["precip"],
        "weather_code": now_bucket["weather_code"],
        "wind_speed": now_bucket["wind_speed"],
        "cloud_cover": now_bucket["cloud_cover"],
        "is_day": now_bucket["is_day"],
    }
    if current:
        cur.update(current)

    by_date: dict[str, list[dict[str, Any]]] = {}
    for h in hourly:
        by_date.setdefault(h["time"][:10], []).append(h)
    daily: list[dict[str, Any]] = []
    for k in range(7):
        d = (base_local.date() + timedelta(days=k)).isoformat()
        items = by_date.get(d, [])
        temps = [x["temperature_2m"] for x in items] or [tmin, tmax]
        daily.append({
            "date": d,
            "temp_max": max(temps),
            "temp_min": min(temps),
            "precip_sum": round(sum(float(x["precip"] or 0) for x in items), 1),
            "precip_prob_max": max([float(x["precip_prob"] or 0) for x in items] or [0.0]),
            "wind_max": max([float(x["wind_speed"] or 0) for x in items] or [wind]),
            "sunrise": f"{d}T04:40",
            "sunset": f"{d}T21:10",
            "weather_code": 1,
            "uv_index_max": 5.0,
        })
    return {
        "timezone": tz_name,
        "utc_offset_seconds": int(base_local.utcoffset().total_seconds()),
        "current": cur,
        "hourly": hourly,
        "daily": daily,
    }


def seed_weather(app, payload: dict[str, Any], now: datetime | None = None,
                 ttl_minutes: int = 30, stale: bool = False) -> None:
    """Кладёт прогноз в кеш БД для текущего местоположения (чтобы тесты не ходили в сеть)."""
    now = now or app.state.clock.now()
    conn = db.connect(app.state.settings.db_path)
    try:
        loc = db.get_location(conn)
        assert loc is not None, "сначала задайте местоположение"
        clean = {k: v for k, v in payload.items() if k not in ("fetched_at", "expires_at", "stale")}
        ttl = -5 if stale else ttl_minutes
        weather_mod.write_cache(
            conn, weather_mod.cache_key(loc), loc, clean,
            now, now + timedelta(minutes=ttl),
        )
        conn.commit()
    finally:
        conn.close()


def plant_profile(library, plant_id: str, **overrides: Any) -> dict[str, Any]:
    prof = copy.deepcopy(library.get(plant_id))
    assert prof is not None, f"нет растения {plant_id} в библиотеке"
    prof.update(overrides)
    return prof


def garden_plant(prof: dict[str, Any], *, instance_id: int = 1, zone_id: int | None = 1,
                 zone_name: str = "Зона 1") -> dict[str, Any]:
    return {"instance_id": instance_id, "plant": prof, "zone_id": zone_id, "zone_name": zone_name, "nickname": ""}


def zone_input(zone_id: int | None = 1, *, zone_name: str = "Зона 1", moisture: float | None = 22.0,
               age_min: float | None = 5.0, moisture_min: float = 30.0, moisture_target: float = 45.0,
               auto_enabled: bool = True, **extra: Any) -> dict[str, Any]:
    item = {
        "zone_id": zone_id, "zone_name": zone_name, "moisture": moisture, "moisture_age_min": age_min,
        "moisture_min": moisture_min, "moisture_target": moisture_target, "auto_enabled": auto_enabled,
        "window1_start": "06:00", "window1_end": "09:00", "window2_start": "18:00", "window2_end": "21:00",
    }
    item.update(extra)
    return item


def care_entry(kind: str, *, plant_id: str | None = None, zone_id: int | None = None,
               days_ago: float = 1.0, now: datetime | None = None) -> dict[str, Any]:
    now = now or SUMMER_NOW
    return {"kind": kind, "plant_id": plant_id, "zone_id": zone_id,
            "ts": iso(now - timedelta(days=days_ago))}


def rule_cards(cards: list[dict[str, Any]], rule: str) -> list[dict[str, Any]]:
    return [c for c in cards if c["rule"] == rule]
