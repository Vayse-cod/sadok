"""Автополив: решения по зонам, команды контроллеру, события полива, планировщик.

Принципы безопасности:
- клапаны нормально закрытые (fail-safe);
- команда water_on всегда имеет срок годности и длительность, контроллер выключает реле сам;
- сервер дублирует лимиты: суточный лимит, минимальный интервал, ожидание отклика датчика;
- при зависшем реле после дедлайна отправляется water_off;
- команда dose (химия) в этой версии намеренно не поддерживается.
"""
from __future__ import annotations

import asyncio
import json
import logging
import threading
import uuid
from datetime import datetime, timedelta, timezone
from typing import Any

from . import db
from .db import connect, get_location, get_watering_config, iso, log_event, parse_dt
from .rules import compute_metrics, get_tz, in_watering_window, next_watering_window_label

logger = logging.getLogger("sadik.irrigation")

# Сериализует такты планировщика и ручные команды в пределах одного процесса:
# фоновый цикл, телеметрия и кнопки в приложении не могут одновременно создать
# две команды полива для одной зоны.
SCHEDULER_LOCK = threading.RLock()

MIN_PULSE_SEC = 10
EVENT_GRACE_SEC = 15
RELAY_OFF_TOLERANCE_SEC = 5
SUPPORTED_COMMANDS = {"water_on", "water_off", "stop_all"}
RESERVED_COMMANDS = {"dose", "spray", "set_config", "reboot", "calibrate"}
TELEMETRY_TYPES = {
    "soil_moisture", "soil_temp", "air_temp", "air_humidity",
    "flow_lpm", "leak", "tank_level", "rain", "battery",
}


# ---------- чтение состояния ----------

def latest_reading(conn, device_id: int | None, ch: int | None, rtype: str) -> dict[str, Any] | None:
    if device_id is None or ch is None:
        return None
    row = conn.execute(
        "SELECT value, ts FROM readings WHERE device_id = ? AND ch = ? AND type = ? "
        "ORDER BY ts DESC, id DESC LIMIT 1",
        (device_id, ch, rtype),
    ).fetchone()
    return dict(row) if row else None


def get_zone_state(conn, zone: dict[str, Any], now: datetime, cfg: dict[str, Any], tz_name: str) -> dict[str, Any]:
    """Собирает всё, что нужно для решения и для отображения состояния зоны."""
    now = now.astimezone(timezone.utc)
    tz = get_tz(tz_name)
    zone = dict(zone)
    device = None
    online = False
    if zone.get("device_id") is not None:
        drow = conn.execute("SELECT * FROM devices WHERE id = ?", (zone["device_id"],)).fetchone()
        if drow is not None:
            device = dict(drow)
            try:
                device["state"] = json.loads(device.get("state") or "{}")
            except ValueError:
                device["state"] = {}
            ls = parse_dt(device.get("last_seen_at"))
            online = ls is not None and (now - ls).total_seconds() <= float(cfg["online_timeout_sec"])
            device["online"] = online
            device["last_seen_age_sec"] = round(max(0.0, (now - ls).total_seconds()), 1) if ls else None

    moisture = None
    moisture_ts = None
    moisture_age_min = None
    if zone.get("device_id") is not None:
        r = latest_reading(conn, zone["device_id"], zone.get("sensor_channel"), "soil_moisture")
        if r is not None:
            ts = parse_dt(r["ts"])
            if ts is not None:
                moisture = round(float(r["value"]), 2)
                moisture_ts = iso(ts)
                moisture_age_min = round(max(0.0, (now - ts).total_seconds()) / 60.0, 1)

    active_row = conn.execute(
        "SELECT * FROM watering_events WHERE zone_id = ? AND stopped_at IS NULL ORDER BY id DESC LIMIT 1",
        (zone["id"],),
    ).fetchone()
    pending_row = conn.execute(
        "SELECT * FROM commands WHERE zone_id = ? AND type = 'water_on' AND status IN ('pending', 'sent') "
        "ORDER BY created_at DESC LIMIT 1",
        (zone["id"],),
    ).fetchone()
    pending = dict(pending_row) if pending_row else None
    if pending and pending.get("expires_at") and parse_dt(pending["expires_at"]) <= now:
        pending = None

    recent = [dict(r) for r in conn.execute(
        "SELECT * FROM watering_events WHERE zone_id = ? AND stopped_at IS NOT NULL "
        "ORDER BY started_at DESC, id DESC LIMIT 5",
        (zone["id"],),
    ).fetchall()]
    last_event = recent[0] if recent else None
    last_auto = [e for e in recent if e["source"] == "auto"][:2]

    local_now = now.astimezone(tz)
    day_start_local = local_now.replace(hour=0, minute=0, second=0, microsecond=0)
    day_start = day_start_local.astimezone(timezone.utc)
    day_end = (day_start_local + timedelta(days=1)).astimezone(timezone.utc)
    used_rows = conn.execute(
        "SELECT planned_sec, actual_sec, stopped_at FROM watering_events "
        "WHERE zone_id = ? AND source = 'auto' AND started_at >= ? AND started_at < ?",
        (zone["id"], iso(day_start), iso(day_end)),
    ).fetchall()
    used_today = 0
    for row in used_rows:
        if row["stopped_at"] is None:
            used_today += int(row["planned_sec"] or 0)
        else:
            used_today += int(row["actual_sec"] if row["actual_sec"] is not None else (row["planned_sec"] or 0))

    return {
        "zone": zone,
        "device": device,
        "online": online,
        "moisture": moisture,
        "moisture_ts": moisture_ts,
        "moisture_age_min": moisture_age_min,
        "active_event": dict(active_row) if active_row else None,
        "pending_command": pending,
        "last_event": last_event,
        "last_auto_events": last_auto,
        "auto_used_today_sec": used_today,
    }


def refresh_event_effect(conn, zone: dict[str, Any], state: dict[str, Any], now: datetime,
                         cfg: dict[str, Any]) -> bool:
    """Когда после полива пришёл «устоявшийся» замер влажности — фиксируем эффект полива."""
    last = state.get("last_event")
    if not last or int(last.get("effect_finalized") or 0):
        return False
    stopped = parse_dt(last.get("stopped_at"))
    if stopped is None:
        return False
    settle_until = stopped + timedelta(minutes=float(cfg["settle_min"]))
    reading = latest_reading(conn, zone.get("device_id"), zone.get("sensor_channel"), "soil_moisture")
    if reading is None:
        return False
    rts = parse_dt(reading["ts"])
    if rts is None or rts <= stopped or rts < settle_until:
        return False
    effect = None
    low = 0
    if last.get("moisture_before") is not None:
        effect = round(float(reading["value"]) - float(last["moisture_before"]), 2)
        low = 1 if effect < 2.0 else 0
    conn.execute(
        "UPDATE watering_events SET moisture_after = ?, effect_pp = ?, effect_low = ?, effect_finalized = 1 "
        "WHERE id = ?",
        (round(float(reading["value"]), 2), effect, low, last["id"]),
    )
    return True


# ---------- чистое решение по зоне ----------

def decide_zone(zone: dict[str, Any], state: dict[str, Any], weather: dict[str, Any] | None,
                now: datetime, tz_name: str, cfg: dict[str, Any]) -> dict[str, Any]:
    """Решение автополива по одной зоне. Чистая функция (без записи в БД)."""
    now_local = now.astimezone(get_tz(tz_name))

    def skip(code: str, reason: str, **extra: Any) -> dict[str, Any]:
        return {"action": "skip", "reason_code": code, "reason": reason, "duration_sec": None, **extra}

    if not zone.get("auto_enabled"):
        return skip("disabled", "Автополив зоны выключен")
    if not cfg.get("enabled", True):
        return skip("paused", "Автополив на паузе")
    device = state.get("device")
    if not device or zone.get("device_id") is None:
        return skip("no_device", "Зона не привязана к контроллеру")
    if not state.get("online"):
        age = device.get("last_seen_age_sec")
        if age is not None:
            return skip("offline", f"Контроллер не на связи {age / 60:.1f} мин")
        return skip("offline", "Контроллер ни разу не выходил на связь")
    if state.get("active_event"):
        return skip("watering", "Идёт полив")
    if state.get("pending_command"):
        return skip("command_pending", "Команда полива уже отправлена контроллеру")
    moisture = state.get("moisture")
    age_min = state.get("moisture_age_min")
    if moisture is None:
        return skip("no_sensor", "Нет данных датчика влажности")
    max_age = float(cfg["sensor_max_age_min"])
    if age_min is None or float(age_min) > max_age:
        return skip("sensor_stale", f"Данные датчика устарели ({float(age_min or 0):.0f} мин > {max_age:.0f} мин)")
    if not in_watering_window(now_local, zone):
        label = next_watering_window_label(now_local, zone)
        return skip("outside_window", f"Вне окна полива; ближайшее окно — {label}", next_window=label)

    mmin = float(zone.get("moisture_min", 30.0))
    target = float(zone.get("moisture_target", 45.0))
    if float(moisture) > mmin:
        return skip("moisture_ok", f"Влажность {float(moisture):.0f}% выше порога {mmin:.0f}%")

    if weather is not None:
        m = compute_metrics(weather, now_local, cfg)
        if m["rain_soon"]:
            return skip(
                "rain_expected",
                f"Ожидается дождь: до {m['rain_h']:.1f} мм, вероятность {m['rain_prob_h']:.0f}% — полив отложен",
            )

    used = int(state.get("auto_used_today_sec") or 0)
    budget = int(zone.get("max_daily_sec", 600))
    remaining = budget - used
    if remaining < MIN_PULSE_SEC:
        return skip("daily_limit", f"Исчерпан суточный лимит автополива ({used} из {budget} с)")

    last = state.get("last_event")
    if last:
        stopped = parse_dt(last.get("stopped_at"))
        if stopped is not None:
            minutes_since = (now - stopped).total_seconds() / 60.0
            min_interval = float(cfg["min_interval_min"])
            if minutes_since < min_interval:
                until = (stopped + timedelta(minutes=min_interval)).astimezone(now_local.tzinfo).strftime("%H:%M")
                return skip("cooldown", f"Пауза после полива; следующая проверка после {until}")
            settle_until = stopped + timedelta(minutes=float(cfg["settle_min"]))
            rts = parse_dt(state.get("moisture_ts"))
            if rts is None or rts < settle_until:
                until = settle_until.astimezone(now_local.tzinfo).strftime("%H:%M")
                return skip("settling", f"Ждём новый замер влажности после полива (после {until})")

    last_auto = state.get("last_auto_events") or []
    if len(last_auto) >= 2 and all(
        int(e.get("effect_finalized") or 0) == 1 and int(e.get("effect_low") or 0) == 1
        for e in last_auto[:2]
    ):
        return skip("no_effect", "Два автополива подряд не повысили влажность — проверьте датчик и подачу воды")

    duration = int(min(int(zone.get("pulse_sec", 90)), remaining, int(cfg["device_max_sec"])))
    if duration < MIN_PULSE_SEC:
        return skip("daily_limit", f"Недостаточно суточного лимита для полива ({remaining} с)")
    return {
        "action": "water",
        "reason_code": "low_moisture",
        "reason": f"Влажность {float(moisture):.0f}% не выше порога {mmin:.0f}% (цель {target:.0f}%)",
        "duration_sec": duration,
    }


# ---------- команды ----------

def expire_stale_commands(conn, now: datetime) -> int:
    rows = conn.execute(
        "SELECT id, zone_id, type FROM commands WHERE status IN ('pending', 'sent') "
        "AND expires_at IS NOT NULL AND expires_at < ?",
        (iso(now),),
    ).fetchall()
    for row in rows:
        conn.execute(
            "UPDATE commands SET status = 'expired', acked_at = ? WHERE id = ? AND status IN ('pending', 'sent')",
            (iso(now), row["id"]),
        )
        log_event(conn, now, "irrigation", f"Команда {row['type']} истекла по сроку годности", level="warning", ref=row["id"])
    return len(rows)


def create_command(conn, *, device_id: int, type_: str, payload: dict[str, Any], now: datetime,
                   source: str = "auto", zone_id: int | None = None, idem_key: str | None = None,
                   ttl_sec: int | None = None) -> dict[str, Any]:
    if type_ not in SUPPORTED_COMMANDS:
        raise ValueError(f"Команда {type_!r} не поддерживается этой версией")
    if idem_key:
        existing = conn.execute("SELECT * FROM commands WHERE idem_key = ?", (idem_key,)).fetchone()
        if existing is not None:
            return dict(existing)
    cid = uuid.uuid4().hex
    expires_at = iso(now + timedelta(seconds=int(ttl_sec))) if ttl_sec is not None else None
    try:
        conn.execute(
            "INSERT INTO commands(id, device_id, type, payload, status, source, zone_id, idem_key, created_at, expires_at) "
            "VALUES(?,?,?,?,?,?,?,?,?,?)",
            (cid, device_id, type_, json.dumps(payload, ensure_ascii=False), "pending", source,
             zone_id, idem_key, iso(now), expires_at),
        )
    except Exception:
        if idem_key:
            existing = conn.execute("SELECT * FROM commands WHERE idem_key = ?", (idem_key,)).fetchone()
            if existing is not None:
                return dict(existing)
        raise
    return dict(conn.execute("SELECT * FROM commands WHERE id = ?", (cid,)).fetchone())


def serialize_command(row: dict[str, Any]) -> dict[str, Any]:
    item = dict(row)
    try:
        item["payload"] = json.loads(item.get("payload") or "{}")
    except ValueError:
        item["payload"] = {}
    if item.get("result"):
        try:
            item["result"] = json.loads(item["result"])
        except ValueError:
            pass
    return item


def take_commands(conn, device: dict[str, Any], now: datetime) -> list[dict[str, Any]]:
    """Команды для устройства: pending выдаются один раз, water_off/stop_all — до подтверждения."""
    expire_stale_commands(conn, now)
    rows = conn.execute(
        "SELECT * FROM commands WHERE device_id = ? AND (status = 'pending' OR "
        "(status = 'sent' AND type IN ('water_off', 'stop_all'))) ORDER BY created_at ASC, id ASC",
        (device["id"],),
    ).fetchall()
    out = []
    for row in rows:
        if row["status"] == "pending":
            conn.execute(
                "UPDATE commands SET status = 'sent', sent_at = ? WHERE id = ? AND status = 'pending'",
                (iso(now), row["id"]),
            )
        out.append({
            "id": row["id"],
            "type": row["type"],
            "payload": json.loads(row["payload"] or "{}"),
            "expires_at": row["expires_at"],
            "created_at": row["created_at"],
        })
    return out


def _finish_event(conn, ev: dict[str, Any], stopped_at: datetime, status: str) -> None:
    started = parse_dt(ev["started_at"])
    actual = int(max(0, (stopped_at - started).total_seconds())) if started else 0
    after = None
    zone = conn.execute("SELECT * FROM zones WHERE id = ?", (ev["zone_id"],)).fetchone()
    if zone is not None and zone["device_id"] is not None and started is not None:
        r = latest_reading(conn, zone["device_id"], zone["sensor_channel"], "soil_moisture")
        if r is not None and parse_dt(r["ts"]) is not None and parse_dt(r["ts"]) >= started:
            after = round(float(r["value"]), 2)
    conn.execute(
        "UPDATE watering_events SET stopped_at = ?, actual_sec = ?, moisture_after = ?, status = ?, effect_finalized = 0 "
        "WHERE id = ? AND stopped_at IS NULL",
        (iso(stopped_at), actual, after, status, ev["id"]),
    )


def _close_events(conn, *, device_id: int, channel: int | None, now: datetime, status: str) -> int:
    sql = "SELECT * FROM watering_events WHERE device_id = ? AND stopped_at IS NULL"
    params: list[Any] = [device_id]
    if channel is not None:
        sql += " AND channel = ?"
        params.append(int(channel))
    closed = 0
    for ev in conn.execute(sql, params).fetchall():
        _finish_event(conn, dict(ev), now, status)
        closed += 1
    return closed


def ack_command(conn, command: dict[str, Any], status: str, result: dict[str, Any] | None,
                now: datetime) -> dict[str, Any]:
    """Обработка подтверждения команды устройством. Идемпотентна."""
    if command["status"] in ("done", "failed", "expired", "cancelled"):
        return dict(command)
    status = "done" if status == "done" else "failed"
    result = result or {}
    conn.execute(
        "UPDATE commands SET status = ?, acked_at = ?, result = ? WHERE id = ?",
        (status, iso(now), json.dumps(result, ensure_ascii=False), command["id"]),
    )
    try:
        payload = json.loads(command.get("payload") or "{}")
    except ValueError:
        payload = {}
    ctype = command["type"]
    device_id = command["device_id"]
    if status == "done":
        if ctype == "water_on":
            zone_id = command.get("zone_id") or payload.get("zone_id")
            zrow = conn.execute("SELECT * FROM zones WHERE id = ?", (zone_id,)).fetchone() if zone_id else None
            if zrow is not None:
                zone = dict(zrow)
                channel = int(payload.get("channel", zone["relay_channel"]))
                duration = int(payload.get("duration_sec", zone["pulse_sec"]))
                reading = latest_reading(conn, device_id, zone["sensor_channel"], "soil_moisture")
                before = round(float(reading["value"]), 2) if reading else None
                existing = conn.execute(
                    "SELECT id FROM watering_events WHERE zone_id = ? AND stopped_at IS NULL", (zone["id"],)
                ).fetchone()
                if existing is None:
                    conn.execute(
                        "INSERT INTO watering_events(zone_id, device_id, channel, command_id, source, reason, "
                        "started_at, planned_sec, moisture_before, status) VALUES(?,?,?,?,?,?,?,?,?,?)",
                        (zone["id"], device_id, channel, command["id"], command.get("source") or "auto",
                         payload.get("reason") or "Полив", iso(now), duration, before, "active"),
                    )
                    log_event(conn, now, "irrigation",
                              f"Полив зоны «{zone['name']}» начат: {duration} с (источник: {command.get('source')})",
                              ref=command["id"])
        elif ctype == "water_off":
            channel = payload.get("channel")
            _close_events(conn, device_id=device_id, channel=int(channel) if channel is not None else None,
                          now=now, status="stopped")
        elif ctype == "stop_all":
            _close_events(conn, device_id=device_id, channel=None, now=now, status="stopped")
    else:
        log_event(conn, now, "irrigation",
                  f"Устройство не выполнило команду {ctype}: {result.get('error') or 'причина не указана'}",
                  level="warning", ref=command["id"])
    return dict(conn.execute("SELECT * FROM commands WHERE id = ?", (command["id"],)).fetchone())


def finalize_active_events(conn, now: datetime, cfg: dict[str, Any]) -> list[dict[str, Any]]:
    """Закрывает события полива по таймеру/телеметрии; при «залипшем» реле шлёт water_off."""
    rows = conn.execute(
        "SELECT e.*, z.name AS zone_name, z.relay_channel AS z_relay FROM watering_events e "
        "JOIN zones z ON z.id = e.zone_id WHERE e.stopped_at IS NULL"
    ).fetchall()
    results: list[dict[str, Any]] = []
    for ev_row in rows:
        ev = dict(ev_row)
        started = parse_dt(ev["started_at"])
        if started is None:
            continue
        planned = int(ev.get("planned_sec") or 0)
        expected_end = started + timedelta(seconds=planned)
        channel = ev["channel"] if ev.get("channel") is not None else ev.get("z_relay")
        relay_state = None
        last_seen = None
        online = False
        drow = conn.execute("SELECT * FROM devices WHERE id = ?", (ev["device_id"],)).fetchone() if ev.get("device_id") else None
        if drow is not None:
            try:
                st = json.loads(drow["state"] or "{}")
            except ValueError:
                st = {}
            relays = st.get("relays") if isinstance(st, dict) else None
            if isinstance(relays, dict):
                relay_state = relays.get(str(channel))
            last_seen = parse_dt(drow["last_seen_at"])
            online = last_seen is not None and (now - last_seen).total_seconds() <= float(cfg["online_timeout_sec"])
        observed_off = (
            online and relay_state == "off" and last_seen is not None
            and last_seen > started + timedelta(seconds=1)
        )
        if observed_off:
            if now >= expected_end - timedelta(seconds=RELAY_OFF_TOLERANCE_SEC):
                _finish_event(conn, ev, expected_end, "done")
                results.append({"event_id": ev["id"], "action": "closed_done"})
            else:
                _finish_event(conn, ev, now, "stopped")
                results.append({"event_id": ev["id"], "action": "closed_early"})
        elif now >= expected_end + timedelta(seconds=EVENT_GRACE_SEC):
            if online and relay_state == "on":
                existing = conn.execute(
                    "SELECT id FROM commands WHERE device_id = ? AND type IN ('water_off', 'stop_all') "
                    "AND status IN ('pending', 'sent')",
                    (ev["device_id"],),
                ).fetchone()
                if existing is None:
                    create_command(
                        conn, device_id=ev["device_id"], type_="water_off",
                        payload={"channel": channel, "zone_id": ev["zone_id"],
                                 "reason": "Реле не выключилось по таймеру"},
                        now=now, source="auto", zone_id=ev["zone_id"],
                    )
                log_event(conn, now, "irrigation",
                          f"Реле зоны «{ev['zone_name']}» осталось включённым после таймера — отправлена команда стоп",
                          level="warning", ref=str(ev["id"]))
                _finish_event(conn, ev, now, "stopped")
                results.append({"event_id": ev["id"], "action": "forced_stop"})
            else:
                _finish_event(conn, ev, expected_end, "done")
                results.append({"event_id": ev["id"], "action": "closed_timer"})
    return results


# ---------- ручное управление ----------

def _device_online(conn, device_id: int | None, now: datetime, cfg: dict[str, Any]) -> dict[str, Any] | None:
    if device_id is None:
        return None
    row = conn.execute("SELECT * FROM devices WHERE id = ?", (device_id,)).fetchone()
    if row is None:
        return None
    last_seen = parse_dt(row["last_seen_at"])
    online = last_seen is not None and (now - last_seen).total_seconds() <= float(cfg["online_timeout_sec"])
    return {"device": dict(row), "online": online}


def cancel_pending_water_on(conn, zone_id: int, now: datetime) -> int:
    rows = conn.execute(
        "SELECT id FROM commands WHERE zone_id = ? AND type = 'water_on' AND status IN ('pending', 'sent')",
        (zone_id,),
    ).fetchall()
    for row in rows:
        conn.execute(
            "UPDATE commands SET status = 'cancelled', acked_at = ?, error = 'Отменена пользователем' WHERE id = ?",
            (iso(now), row["id"]),
        )
    return len(rows)


def request_manual_watering(conn, zone: dict[str, Any], duration_sec: int, now: datetime,
                            cfg: dict[str, Any]) -> dict[str, Any]:
    info = _device_online(conn, zone.get("device_id"), now, cfg)
    if info is None:
        raise ValueError("Зона не привязана к контроллеру — ручной полив недоступен")
    if not info["online"]:
        raise ValueError("Контроллер не на связи — команда не отправлена")
    active = conn.execute(
        "SELECT id FROM watering_events WHERE zone_id = ? AND stopped_at IS NULL", (zone["id"],)
    ).fetchone()
    if active is not None:
        raise ValueError("В зоне уже идёт полив — сначала остановите его или дождитесь окончания")
    pending = conn.execute(
        "SELECT id FROM commands WHERE zone_id = ? AND type = 'water_on' AND status IN ('pending', 'sent')",
        (zone["id"],),
    ).fetchone()
    if pending is not None:
        raise ValueError("Команда полива уже отправлена контроллеру — подождите несколько секунд")
    max_sec = int(min(cfg["max_manual_sec"], cfg["device_max_sec"]))
    if duration_sec < 5 or duration_sec > max_sec:
        raise ValueError(f"Длительность ручного полива — от 5 до {max_sec} с")
    command = create_command(
        conn, device_id=zone["device_id"], type_="water_on",
        payload={"channel": int(zone["relay_channel"]), "duration_sec": int(duration_sec),
                 "zone_id": zone["id"], "reason": "Ручной полив из приложения"},
        now=now, source="manual", zone_id=zone["id"], ttl_sec=int(cfg["command_ttl_sec"]),
    )
    log_event(conn, now, "irrigation", f"Ручной полив зоны «{zone['name']}»: {duration_sec} с", ref=command["id"])
    return command


def request_stop(conn, zone: dict[str, Any], now: datetime, cfg: dict[str, Any]) -> dict[str, Any]:
    info = _device_online(conn, zone.get("device_id"), now, cfg)
    if info is None:
        raise ValueError("Зона не привязана к контроллеру")
    if not info["online"]:
        raise ValueError("Контроллер не на связи — команда не доставлена. Закройте кран вручную.")
    cancel_pending_water_on(conn, zone["id"], now)
    command = create_command(
        conn, device_id=zone["device_id"], type_="water_off",
        payload={"channel": int(zone["relay_channel"]), "zone_id": zone["id"], "reason": "Остановка из приложения"},
        now=now, source="manual", zone_id=zone["id"],
    )
    log_event(conn, now, "irrigation", f"Команда остановки полива зоны «{zone['name']}»", ref=command["id"])
    return command


def request_stop_all(conn, now: datetime, cfg: dict[str, Any]) -> list[dict[str, Any]]:
    devices = conn.execute("SELECT * FROM devices").fetchall()
    commands: list[dict[str, Any]] = []
    for d in devices:
        conn.execute(
            "UPDATE commands SET status = 'cancelled', acked_at = ?, error = 'Отменена пользователем' "
            "WHERE device_id = ? AND type = 'water_on' AND status IN ('pending', 'sent')",
            (iso(now), d["id"]),
        )
        commands.append(create_command(
            conn, device_id=d["id"], type_="stop_all", payload={"reason": "Аварийная остановка из приложения"},
            now=now, source="manual",
        ))
    if commands:
        log_event(conn, now, "irrigation", "Отправлена команда «Стоп всё»", level="warning")
    return commands


# ---------- планировщик ----------

def run_scheduler_tick(app, now: datetime | None = None) -> dict[str, Any]:
    """Один такт планировщика (потокобезопасно: такты выполняются строго по очереди)."""
    with SCHEDULER_LOCK:
        return _run_scheduler_tick_locked(app, now)


def _run_scheduler_tick_locked(app, now: datetime | None = None) -> dict[str, Any]:
    """Один такт планировщика: погода, закрытие событий, решения и команды автополива."""
    settings = app.state.settings
    if now is None:
        now = app.state.clock.now()
    now = now.astimezone(timezone.utc)
    conn = connect(settings.db_path)
    try:
        cfg = get_watering_config(conn)
        location = get_location(conn)
        tz_name = location.get("timezone") if location else None
        weather = None
        weather_info: dict[str, Any] = {"error": None, "stale": True, "source": "none"}
        if location is not None:
            from .weather import get_weather

            weather, weather_info = get_weather(
                conn, location, now, settings.weather_ttl_sec, settings.weather_http_timeout_sec
            )

        expired = expire_stale_commands(conn, now)
        finalized = finalize_active_events(conn, now, cfg)

        zones = [dict(r) for r in conn.execute("SELECT * FROM zones ORDER BY sort_order, id").fetchall()]
        decisions: list[dict[str, Any]] = []
        for zone in zones:
            state = get_zone_state(conn, zone, now, cfg, tz_name)
            if refresh_event_effect(conn, zone, state, now, cfg):
                state = get_zone_state(conn, zone, now, cfg, tz_name)
            decision = decide_zone(zone, state, weather, now, tz_name, cfg)
            decision["zone_id"] = zone["id"]
            decision["zone_name"] = zone["name"]
            if decision["action"] == "water":
                command = create_command(
                    conn, device_id=zone["device_id"], type_="water_on",
                    payload={"channel": int(zone["relay_channel"]), "duration_sec": decision["duration_sec"],
                             "zone_id": zone["id"], "reason": decision["reason"]},
                    now=now, source="auto", zone_id=zone["id"], ttl_sec=int(cfg["command_ttl_sec"]),
                )
                decision["command_id"] = command["id"]
                log_event(conn, now, "irrigation",
                          f"Автополив зоны «{zone['name']}»: {decision['duration_sec']} с — {decision['reason']}",
                          ref=command["id"])
            decisions.append(decision)

        keep_days = int(cfg.get("keep_readings_days", 14))
        conn.execute("DELETE FROM readings WHERE ts < ?", (iso(now - timedelta(days=keep_days)),))
        conn.commit()
        summary = {
            "now": iso(now),
            "tz_name": tz_name,
            "weather_source": weather_info.get("source"),
            "weather_error": weather_info.get("error"),
            "expired_commands": expired,
            "finalized_events": finalized,
            "decisions": decisions,
        }
        app.state.last_tick = summary
        return summary
    finally:
        conn.close()


async def scheduler_loop(app) -> None:
    interval = float(app.state.settings.scheduler_interval_sec)
    while True:
        try:
            await asyncio.to_thread(run_scheduler_tick, app)
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # noqa: BLE001 — планировщик не должен падать
            logger.exception("Ошибка такта планировщика: %s", exc)
        await asyncio.sleep(interval)
