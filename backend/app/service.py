"""Сервисный слой: сборка данных для рекомендаций и обзора полива."""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone
from typing import Any

from . import db, irrigation
from .db import get_location, get_watering_config, iso, parse_dt, weather_cache_key
from .rules import build_recommendations, compute_metrics, get_tz, summarize
from .weather import enrich_weather, get_weather, read_cache

DEFAULT_TZ = "Europe/Moscow"


def location_tz(conn) -> str:
    loc = get_location(conn)
    return (loc or {}).get("timezone") or DEFAULT_TZ


def collect_garden_plants(conn, library) -> list[dict[str, Any]]:
    rows = conn.execute(
        "SELECT gp.*, z.name AS zone_name FROM garden_plants gp "
        "LEFT JOIN zones z ON z.id = gp.zone_id ORDER BY gp.id"
    ).fetchall()
    result = []
    for row in rows:
        prof = library.get(row["plant_id"])
        if prof is None:
            continue
        result.append({
            "instance_id": row["id"],
            "plant": prof,
            "zone_id": row["zone_id"],
            "zone_name": row["zone_name"] or ("Без зоны" if row["zone_id"] is None else f"Зона {row['zone_id']}"),
            "nickname": row["nickname"],
            "planted_on": row["planted_on"],
            "quantity": row["quantity"],
        })
    return result


def collect_zone_inputs(conn, now: datetime, cfg: dict[str, Any], tz_name: str) -> list[dict[str, Any]]:
    zones_out: list[dict[str, Any]] = []
    rows = conn.execute("SELECT * FROM zones ORDER BY sort_order, id").fetchall()
    for row in rows:
        zone = dict(row)
        state = irrigation.get_zone_state(conn, zone, now, cfg, tz_name)
        item = dict(zone)
        item["zone_id"] = zone["id"]
        item["zone_name"] = zone["name"]
        item["moisture"] = state["moisture"]
        item["moisture_age_min"] = state["moisture_age_min"]
        # Полив уже идёт или команда в очереди — рекомендация «Полейте» не нужна.
        item["watering_now"] = bool(state["active_event"] or state["pending_command"])
        zones_out.append(item)
    return zones_out


def advice_payload(conn, library, settings, now: datetime) -> dict[str, Any]:
    now = now.astimezone(timezone.utc)
    location = get_location(conn)
    tz_name = (location or {}).get("timezone") or DEFAULT_TZ
    cfg = get_watering_config(conn)
    weather = None
    weather_info: dict[str, Any] = {"error": "Местоположение сада не задано", "stale": True, "source": "none"}
    if location is not None:
        weather, weather_info = get_weather(
            conn, location, now, settings.weather_ttl_sec, settings.weather_http_timeout_sec
        )
    plants = collect_garden_plants(conn, library)
    zones = collect_zone_inputs(conn, now, cfg, tz_name)
    care_log = [dict(r) for r in conn.execute(
        "SELECT kind, title, plant_id, zone_id, ts FROM care_log WHERE ts >= ? ORDER BY ts DESC LIMIT 300",
        (iso(now - timedelta(days=60)),),
    ).fetchall()]
    cards = build_recommendations(
        plants=plants, zones=zones, weather=weather, weather_error=weather_info.get("error"),
        now=now, tz_name=tz_name, care_log=care_log, cfg=cfg, location_set=location is not None,
    )
    weather_out = None
    if weather is not None:
        weather_slim = {k: v for k, v in weather.items() if k != "hourly"}
        weather_out = enrich_weather(weather_slim)
        weather_out["stale"] = bool(weather_info.get("stale"))
    local = now.astimezone(get_tz(tz_name))
    return {
        "generated_at": iso(now),
        "local_time": local.isoformat(timespec="minutes"),
        "timezone": tz_name,
        "location": {"name": location.get("name"), "lat": location.get("lat"), "lon": location.get("lon")} if location else None,
        "weather": weather_out,
        "weather_info": weather_info,
        "recommendations": cards,
        "summary": summarize(cards),
    }


def _serialize_event(row: dict[str, Any] | None, now: datetime) -> dict[str, Any] | None:
    if not row:
        return None
    item = dict(row)
    started = parse_dt(item.get("started_at"))
    stopped = parse_dt(item.get("stopped_at"))
    remaining = None
    if stopped is None and started is not None:
        remaining = max(0, int(item.get("planned_sec") or 0) - int((now - started).total_seconds()))
    item["remaining_sec"] = remaining
    return item


def watering_overview(conn, app, now: datetime) -> dict[str, Any]:
    now = now.astimezone(timezone.utc)
    cfg = get_watering_config(conn)
    location = get_location(conn)
    tz_name = (location or {}).get("timezone") or DEFAULT_TZ
    weather = None
    if location is not None:
        cached = read_cache(conn, weather_cache_key(location))
        if cached is not None:
            expires = parse_dt(cached.get("expires_at"))
            weather = cached
            if expires is not None and now > expires:
                weather = dict(cached)
                weather["stale"] = True
    zones_out: list[dict[str, Any]] = []
    rows = conn.execute("SELECT * FROM zones ORDER BY sort_order, id").fetchall()
    for row in rows:
        zone = dict(row)
        state = irrigation.get_zone_state(conn, zone, now, cfg, tz_name)
        decision = irrigation.decide_zone(zone, state, weather, now, tz_name, cfg)
        device = state.get("device")
        relays = ((device or {}).get("state") or {}).get("relays") if device else None
        relay_state = relays.get(str(zone["relay_channel"])) if isinstance(relays, dict) else None
        item = {
            "id": zone["id"], "name": zone["name"], "device_id": zone["device_id"],
            "device_name": (device or {}).get("name"),
            "device_online": bool(state["online"]),
            "device_last_seen_age_sec": (device or {}).get("last_seen_age_sec"),
            "relay_channel": zone["relay_channel"], "sensor_channel": zone["sensor_channel"],
            "relay_state": relay_state,
            "moisture": state["moisture"], "moisture_ts": state["moisture_ts"],
            "moisture_age_min": state["moisture_age_min"],
            "moisture_min": zone["moisture_min"], "moisture_target": zone["moisture_target"],
            "pulse_sec": zone["pulse_sec"], "max_daily_sec": zone["max_daily_sec"],
            "auto_enabled": bool(zone["auto_enabled"]),
            "window1_start": zone["window1_start"], "window1_end": zone["window1_end"],
            "window2_start": zone["window2_start"], "window2_end": zone["window2_end"],
            "crop_note": zone["crop_note"], "sort_order": zone["sort_order"],
            "active_event": _serialize_event(state["active_event"], now),
            "pending_command": state["pending_command"],
            "last_event": _serialize_event(state["last_event"], now),
            "auto_used_today_sec": state["auto_used_today_sec"],
            "auto_remaining_today_sec": max(0, int(zone["max_daily_sec"]) - int(state["auto_used_today_sec"])),
            "decision": decision,
        }
        zones_out.append(item)
    return {
        "now": iso(now),
        "local_time": now.astimezone(get_tz(tz_name)).isoformat(timespec="minutes"),
        "timezone": tz_name,
        "config": cfg,
        "zones": zones_out,
        "last_tick": getattr(app.state, "last_tick", None),
        "events": [serialize_event_row(r) for r in conn.execute(
            "SELECT e.*, z.name AS zone_name FROM watering_events e LEFT JOIN zones z ON z.id = e.zone_id "
            "ORDER BY e.started_at DESC, e.id DESC LIMIT 20"
        ).fetchall()],
    }


def serialize_event_row(row) -> dict[str, Any]:
    item = dict(row)
    item["is_active"] = item.get("stopped_at") is None
    return item


def serialize_device(row) -> dict[str, Any]:
    item = dict(row)
    item.pop("token_hash", None)
    try:
        item["state"] = json.loads(item.get("state") or "{}")
    except ValueError:
        item["state"] = {}
    return item


def device_online(device_row, now: datetime, cfg: dict[str, Any]) -> bool:
    last_seen = parse_dt(device_row["last_seen_at"])
    return last_seen is not None and (now - last_seen).total_seconds() <= float(cfg["online_timeout_sec"])
