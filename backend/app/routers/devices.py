"""Контроллеры (устройства): регистрация, токены, состояние."""
from __future__ import annotations

from datetime import datetime
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, status

from .. import auth, db, service
from ..db import iso, log_event
from ..schemas import DeviceIn
from .deps import get_conn, get_now

router = APIRouter(prefix="/api/v1", tags=["devices"])


def _device_or_404(conn, device_id: int) -> dict[str, Any]:
    row = conn.execute("SELECT * FROM devices WHERE id = ?", (device_id,)).fetchone()
    if row is None:
        raise HTTPException(status_code=404, detail="Контроллер не найден")
    return dict(row)


@router.get("/devices")
def list_devices(conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    cfg = db.get_watering_config(conn)
    rows = conn.execute("SELECT * FROM devices ORDER BY id").fetchall()
    items = []
    for row in rows:
        d = dict(row)
        item = service.serialize_device(d)
        item["online"] = service.device_online(d, now, cfg)
        zones = conn.execute("SELECT id, name FROM zones WHERE device_id = ? ORDER BY sort_order, id", (d["id"],)).fetchall()
        item["zones"] = [dict(z) for z in zones]
        items.append(item)
    return {"devices": items, "server_time": iso(now), "online_timeout_sec": cfg["online_timeout_sec"]}


@router.post("/devices", status_code=status.HTTP_201_CREATED)
def create_device(body: DeviceIn, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    token = auth.generate_device_token()
    cur = conn.execute(
        "INSERT INTO devices(name, kind, token_hash, created_at) VALUES(?,?,?,?)",
        (body.name.strip(), body.kind, auth.device_token_hash(token), iso(now)),
    )
    log_event(conn, now, "device", f"Добавлен контроллер «{body.name.strip()}» ({body.kind})", ref=str(cur.lastrowid))
    conn.commit()
    device = _device_or_404(conn, cur.lastrowid)
    return {
        "device": service.serialize_device(device),
        "token": token,
        "note": "Сохраните токен: он показывается один раз и нужен для прошивки контроллера.",
    }


@router.post("/devices/{device_id}/token")
def rotate_device_token(device_id: int, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    _device_or_404(conn, device_id)
    token = auth.generate_device_token()
    conn.execute("UPDATE devices SET token_hash = ? WHERE id = ?", (auth.device_token_hash(token), device_id))
    log_event(conn, now, "device", f"Перевыпущен токен контроллера #{device_id}", level="warning", ref=str(device_id))
    conn.commit()
    device = _device_or_404(conn, device_id)
    return {
        "device": service.serialize_device(device),
        "token": token,
        "note": "Старый токен больше не действует. Обновите прошивку контроллера.",
    }


@router.delete("/devices/{device_id}")
def delete_device(device_id: int, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    device = _device_or_404(conn, device_id)
    conn.execute("DELETE FROM devices WHERE id = ?", (device_id,))
    log_event(conn, now, "device", f"Удалён контроллер «{device['name']}»", level="warning", ref=str(device_id))
    conn.commit()
    return {"ok": True}
