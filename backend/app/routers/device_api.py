"""Протокол контроллера: телеметрия, выдача команд, подтверждения (ACK).

Авторизация — токен устройства (Authorization: Bearer <token>).
Эндпоинты намеренно не используют пароль владельца и CSRF.
"""
from __future__ import annotations

import json
import logging
import math
from datetime import datetime, timedelta, timezone
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, status

from .. import auth, db, irrigation
from ..db import iso, parse_dt
from ..schemas import AckIn, TelemetryIn
from .deps import get_conn, get_now

logger = logging.getLogger("sadik.device")

router = APIRouter(prefix="/api/device", tags=["device"])

RANGE_0_100 = {"soil_moisture", "air_humidity", "tank_level", "battery", "rain"}


@router.post("/telemetry")
def telemetry(body: TelemetryIn, request: Request, device: dict[str, Any] = Depends(auth.require_device),
              conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    now = now.astimezone(timezone.utc)
    valid: list[Any] = []
    problems: list[str] = []
    for r in body.readings:
        if r.type not in irrigation.TELEMETRY_TYPES:
            problems.append(f"неизвестный тип показателя «{r.type}» (канал {r.ch})")
            continue
        if not math.isfinite(r.value):
            problems.append(f"нечисловое значение (канал {r.ch})")
            continue
        if r.type in RANGE_0_100 and not (0.0 <= r.value <= 100.0):
            problems.append(f"{r.type} вне диапазона 0–100: {r.value} (канал {r.ch})")
            continue
        valid.append(r)
    problems.extend(str(f)[:200] for f in body.faults)

    client_ip = request.client.host if request.client else None
    state = {
        "relays": dict(body.relays),
        "rssi": body.rssi,
        "seq": body.seq,
        "uptime_sec": body.uptime_sec,
        "faults": [str(f)[:200] for f in body.faults],
        "updated_at": iso(now),
    }
    conn.execute(
        "UPDATE devices SET last_seen_at = ?, last_ip = ?, firmware = COALESCE(NULLIF(?, ''), firmware), state = ? "
        "WHERE id = ?",
        (iso(now), client_ip, body.fw[:64], json.dumps(state, ensure_ascii=False), device["id"]),
    )
    for r in valid:
        conn.execute(
            "INSERT INTO readings(device_id, ch, type, value, ts) VALUES(?,?,?,?,?)",
            (device["id"], r.ch, r.type, float(r.value), iso(now)),
        )
    if problems:
        message = f"Контроллер «{device['name']}»: " + "; ".join(problems)[:500]
        last = conn.execute(
            "SELECT ts, message FROM events WHERE category = 'device' AND ref = ? ORDER BY id DESC LIMIT 1",
            (str(device["id"]),),
        ).fetchone()
        repeated = (
            last is not None and last["message"] == message
            and parse_dt(last["ts"]) is not None and parse_dt(last["ts"]) >= now - timedelta(minutes=10)
        )
        if not repeated:
            db.log_event(conn, now, "device", message, level="warning", ref=str(device["id"]))
    conn.commit()

    # Сразу пересчитываем решения: если влажность ниже порога, команда появится до следующего опроса.
    tick_error = None
    try:
        irrigation.run_scheduler_tick(request.app, now)
    except Exception as exc:  # noqa: BLE001 — телеметрия не должна падать из-за планировщика
        tick_error = str(exc)
        logger.exception("Ошибка такта планировщика после телеметрии: %s", exc)

    cfg = db.get_watering_config(conn)
    irrigation.expire_stale_commands(conn, now)
    ready = conn.execute(
        "SELECT COUNT(*) AS c FROM commands WHERE device_id = ? AND (status = 'pending' OR "
        "(status = 'sent' AND type IN ('water_off', 'stop_all')))",
        (device["id"],),
    ).fetchone()["c"]
    conn.commit()
    return {
        "ok": True,
        "server_time": iso(now),
        "ack_seq": body.seq,
        "commands_ready": ready,
        "warnings": problems or None,
        "tick_error": tick_error,
        "poll_after_sec": 2,
    }


@router.get("/commands")
def get_commands(device: dict[str, Any] = Depends(auth.require_device), conn=Depends(get_conn),
                 now: datetime = Depends(get_now)) -> dict[str, Any]:
    now = now.astimezone(timezone.utc)
    commands = irrigation.take_commands(conn, device, now)
    conn.commit()
    return {"commands": commands, "server_time": iso(now)}


@router.post("/commands/{command_id}/ack")
def ack(command_id: str, body: AckIn, device: dict[str, Any] = Depends(auth.require_device),
        conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    now = now.astimezone(timezone.utc)
    row = conn.execute(
        "SELECT * FROM commands WHERE id = ? AND device_id = ?", (command_id, device["id"])
    ).fetchone()
    if row is None:
        raise HTTPException(status.HTTP_404_NOT_FOUND, "Команда не найдена")
    command = dict(row)
    if command["type"] not in irrigation.SUPPORTED_COMMANDS:
        raise HTTPException(status.HTTP_400_BAD_REQUEST, "Тип команды не поддерживается")
    updated = irrigation.ack_command(conn, command, body.status, body.result, now)
    conn.commit()
    return {"ok": True, "command": irrigation.serialize_command(updated), "server_time": iso(now)}
