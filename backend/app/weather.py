"""Погода и геокодинг: Open-Meteo (без API-ключа), нормализация и кеш в SQLite."""
from __future__ import annotations

import json
import sqlite3
from datetime import datetime, timedelta, timezone
from typing import Any, Callable

import httpx

from .library import weather_code_info

FORECAST_URL = "https://api.open-meteo.com/v1/forecast"
GEOCODE_URL = "https://geocoding-api.open-meteo.com/v1/search"

CURRENT_FIELDS = (
    "temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,"
    "weather_code,wind_speed_10m,cloud_cover,is_day"
)
HOURLY_FIELDS = (
    "temperature_2m,relative_humidity_2m,precipitation_probability,precipitation,"
    "wind_speed_10m,cloud_cover,weather_code,is_day,et0_fao_evapotranspiration"
)
DAILY_FIELDS = (
    "weather_code,temperature_2m_max,temperature_2m_min,precipitation_sum,"
    "precipitation_probability_max,wind_speed_10m_max,sunrise,sunset,uv_index_max"
)

WeatherFetcher = Callable[[dict[str, Any], float], dict[str, Any]]


class WeatherError(RuntimeError):
    pass


def cache_key(location: dict[str, Any]) -> str:
    return f"{round(float(location['lat']), 4)},{round(float(location['lon']), 4)}"


def build_forecast_params(location: dict[str, Any]) -> dict[str, Any]:
    return {
        "latitude": float(location["lat"]),
        "longitude": float(location["lon"]),
        "current": CURRENT_FIELDS,
        "hourly": HOURLY_FIELDS,
        "daily": DAILY_FIELDS,
        "timezone": "auto",
        "forecast_days": 7,
        "wind_speed_unit": "ms",
    }


def fetch_forecast(location: dict[str, Any], timeout: float = 6.0) -> dict[str, Any]:
    """Запрос к Open-Meteo. Бросает WeatherError при любой сетевой ошибке."""
    try:
        resp = httpx.get(FORECAST_URL, params=build_forecast_params(location), timeout=timeout)
        resp.raise_for_status()
        data = resp.json()
    except (httpx.HTTPError, ValueError) as exc:
        raise WeatherError(f"Не удалось получить прогноз погоды: {exc}") from exc
    if not isinstance(data, dict) or "hourly" not in data or "current" not in data:
        raise WeatherError("Неожиданный формат ответа Open-Meteo")
    return data


def _num(seq: list[Any] | None, i: int, default: float | None = None) -> float | None:
    if not seq or i >= len(seq):
        return default
    value = seq[i]
    try:
        if value is None:
            return default
        return float(value)
    except (TypeError, ValueError):
        return default


def normalize_forecast(raw: dict[str, Any]) -> dict[str, Any]:
    """Приводит сырой ответ Open-Meteo к компактному предсказуемому виду."""
    cur_raw = raw.get("current") or {}
    hourly_raw = raw.get("hourly") or {}
    daily_raw = raw.get("daily") or {}

    hourly: list[dict[str, Any]] = []
    times = hourly_raw.get("time") or []
    for i, t in enumerate(times):
        hourly.append({
            "time": t,
            "temperature_2m": _num(hourly_raw.get("temperature_2m"), i),
            "humidity": _num(hourly_raw.get("relative_humidity_2m"), i),
            "precip_prob": _num(hourly_raw.get("precipitation_probability"), i, 0.0),
            "precip": _num(hourly_raw.get("precipitation"), i, 0.0),
            "wind_speed": _num(hourly_raw.get("wind_speed_10m"), i, 0.0),
            "cloud_cover": _num(hourly_raw.get("cloud_cover"), i, 0.0),
            "weather_code": hourly_raw.get("weather_code", [None] * len(times))[i] if i < len(hourly_raw.get("weather_code") or []) else None,
            "is_day": hourly_raw.get("is_day", [None] * len(times))[i] if i < len(hourly_raw.get("is_day") or []) else None,
            "et0": _num(hourly_raw.get("et0_fao_evapotranspiration"), i, 0.0),
        })

    daily: list[dict[str, Any]] = []
    d_times = daily_raw.get("time") or []

    def _d(key: str, i: int, default: float | None = None) -> Any:
        seq = daily_raw.get(key) or []
        if i >= len(seq):
            return default
        return seq[i]

    for i, d in enumerate(d_times):
        daily.append({
            "date": d,
            "temp_max": _num(daily_raw.get("temperature_2m_max"), i),
            "temp_min": _num(daily_raw.get("temperature_2m_min"), i),
            "precip_sum": _num(daily_raw.get("precipitation_sum"), i, 0.0),
            "precip_prob_max": _num(daily_raw.get("precipitation_probability_max"), i, 0.0),
            "wind_max": _num(daily_raw.get("wind_speed_10m_max"), i, 0.0),
            "sunrise": _d("sunrise", i),
            "sunset": _d("sunset", i),
            "weather_code": _d("weather_code", i),
            "uv_index_max": _num(daily_raw.get("uv_index_max"), i),
        })

    current = {
        "time": cur_raw.get("time"),
        "temperature": _num([cur_raw.get("temperature_2m")], 0),
        "feels_like": _num([cur_raw.get("apparent_temperature")], 0),
        "humidity": _num([cur_raw.get("relative_humidity_2m")], 0),
        "precipitation": _num([cur_raw.get("precipitation")], 0, 0.0),
        "weather_code": cur_raw.get("weather_code"),
        "wind_speed": _num([cur_raw.get("wind_speed_10m")], 0, 0.0),
        "cloud_cover": _num([cur_raw.get("cloud_cover")], 0, 0.0),
        "is_day": cur_raw.get("is_day"),
    }
    return {
        "timezone": raw.get("timezone"),
        "utc_offset_seconds": raw.get("utc_offset_seconds"),
        "current": current,
        "hourly": hourly,
        "daily": daily,
    }


def enrich_weather(payload: dict[str, Any]) -> dict[str, Any]:
    """Добавляет текстовые описания погодных кодов (для UI)."""
    result = dict(payload)
    cur = dict(result.get("current") or {})
    text, emoji = weather_code_info(cur.get("weather_code"))
    cur["description"] = text
    cur["emoji"] = emoji
    result["current"] = cur
    daily = []
    for d in result.get("daily") or []:
        item = dict(d)
        text, emoji = weather_code_info(item.get("weather_code"))
        item["description"] = text
        item["emoji"] = emoji
        daily.append(item)
    result["daily"] = daily
    return result


# ---------- кеш ----------

def read_cache(conn: sqlite3.Connection, key: str) -> dict[str, Any] | None:
    row = conn.execute(
        "SELECT fetched_at, expires_at, payload FROM weather_cache WHERE key = ?", (key,)
    ).fetchone()
    if row is None:
        return None
    try:
        payload = json.loads(row["payload"])
    except ValueError:
        return None
    payload["fetched_at"] = row["fetched_at"]
    payload["expires_at"] = row["expires_at"]
    return payload


def write_cache(conn: sqlite3.Connection, key: str, location: dict[str, Any],
                payload: dict[str, Any], fetched_at: datetime, expires_at: datetime) -> None:
    conn.execute(
        "INSERT INTO weather_cache(key, location_json, fetched_at, expires_at, payload) "
        "VALUES(?,?,?,?,?) ON CONFLICT(key) DO UPDATE SET "
        "location_json = excluded.location_json, fetched_at = excluded.fetched_at, "
        "expires_at = excluded.expires_at, payload = excluded.payload",
        (
            key,
            json.dumps(location, ensure_ascii=False),
            fetched_at.astimezone(timezone.utc).isoformat(timespec="seconds"),
            expires_at.astimezone(timezone.utc).isoformat(timespec="seconds"),
            json.dumps(payload, ensure_ascii=False),
        ),
    )


def get_weather(
    conn: sqlite3.Connection,
    location: dict[str, Any],
    now: datetime,
    ttl_sec: int = 1800,
    timeout: float = 6.0,
    force: bool = False,
    fetcher: WeatherFetcher | None = None,
) -> tuple[dict[str, Any] | None, dict[str, Any]]:
    """Возвращает (нормализованный прогноз с метаданными, info).

    info = {"error": str|None, "stale": bool, "source": "cache"|"network"|"none"}
    При недоступности сети отдаёт устаревший кеш с stale=True.
    """
    key = cache_key(location)
    cached = read_cache(conn, key)
    now_utc = now.astimezone(timezone.utc)
    if cached is not None and not force:
        expires = datetime.fromisoformat(cached["expires_at"])
        if now_utc <= expires:
            return cached, {"error": None, "stale": False, "source": "cache"}

    fetch = fetcher or fetch_forecast
    try:
        raw = fetch(location, timeout)
        payload = normalize_forecast(raw)
        fetched_at = now_utc
        expires_at = now_utc + timedelta(seconds=ttl_sec)
        write_cache(conn, key, location, payload, fetched_at, expires_at)
        conn.commit()
        stored = dict(payload)
        stored["fetched_at"] = fetched_at.isoformat(timespec="seconds")
        stored["expires_at"] = expires_at.isoformat(timespec="seconds")
        return stored, {"error": None, "stale": False, "source": "network"}
    except WeatherError as exc:
        if cached is not None:
            cached["stale"] = True
            return cached, {"error": str(exc), "stale": True, "source": "cache"}
        return None, {"error": str(exc), "stale": True, "source": "none"}


def geocode(query: str, timeout: float = 6.0, count: int = 5) -> list[dict[str, Any]]:
    q = (query or "").strip()
    if len(q) < 2:
        return []
    try:
        resp = httpx.get(
            GEOCODE_URL,
            params={"name": q, "count": count, "language": "ru", "format": "json"},
            timeout=timeout,
        )
        resp.raise_for_status()
        data = resp.json()
    except (httpx.HTTPError, ValueError) as exc:
        raise WeatherError(f"Не удалось выполнить поиск места: {exc}") from exc
    results = []
    for item in data.get("results") or []:
        results.append({
            "name": item.get("name", ""),
            "country": item.get("country", ""),
            "admin1": item.get("admin1", ""),
            "lat": item.get("latitude"),
            "lon": item.get("longitude"),
            "timezone": item.get("timezone") or "Europe/Moscow",
            "population": item.get("population"),
            "label": ", ".join(x for x in (item.get("name"), item.get("admin1"), item.get("country")) if x),
        })
    return results
