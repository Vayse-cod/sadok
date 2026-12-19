"""Управление поливом: обзор, настройки автоматики, ручной полив, журнал событий."""
from __future__ import annotations

from datetime import datetime
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status

from .. import db, irrigation, service
from ..db import iso
from ..schemas import ManualWaterIn, WateringConfigIn, ZoneStopIn
from .deps import get_conn, get_now

router = APIRouter(prefix="/api/v1/watering", tags=["watering"])


def _zone_or_404(conn, zone_id: int) -> dict[str, Any]:
    row = conn.execute("SELECT * FROM zones WHERE id = ?", (zone_id,)).fetchone()
    if row is None:
        raise HTTPException(status_code=404, detail="Зона не найдена")
    return dict(row)


@router.get("/overview")
def overview(request: Request, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    return service.watering_overview(conn, request.app, now)


@router.put("/config")
def update_config(body: WateringConfigIn, conn=Depends(get_conn)) -> dict[str, Any]:
    cfg = db.get_watering_config(conn)
    patch = body.model_dump(exclude_unset=True)
    for key, value in patch.items():
        if value is not None:
            cfg[key] = value
    db.set_setting(conn, "watering_config", cfg)
    conn.commit()
    return {"config": cfg}


@router.post("/manual")
def manual_watering(body: ManualWaterIn, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    zone = _zone_or_404(conn, body.zone_id)
    cfg = db.get_watering_config(conn)
    try:
        with irrigation.SCHEDULER_LOCK:
            command = irrigation.request_manual_watering(conn, zone, body.duration_sec, now, cfg)
            conn.commit()
    except ValueError as exc:
        conn.rollback()
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail=str(exc)) from exc
    return {"command": irrigation.serialize_command(command)}


@router.post("/stop")
def stop_zone(body: ZoneStopIn, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    zone = _zone_or_404(conn, body.zone_id)
    cfg = db.get_watering_config(conn)
    try:
        with irrigation.SCHEDULER_LOCK:
            command = irrigation.request_stop(conn, zone, now, cfg)
            conn.commit()
    except ValueError as exc:
        conn.rollback()
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail=str(exc)) from exc
    return {"command": irrigation.serialize_command(command)}


@router.post("/stop-all")
def stop_all(conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    cfg = db.get_watering_config(conn)
    with irrigation.SCHEDULER_LOCK:
        commands = irrigation.request_stop_all(conn, now, cfg)
        conn.commit()
    return {"commands": [irrigation.serialize_command(c) for c in commands]}


@router.post("/tick")
def run_tick(request: Request) -> dict[str, Any]:
    """Внеплановый такт планировщика (обновить погоду, пересчитать решения, отправить команды)."""
    return irrigation.run_scheduler_tick(request.app)


@router.get("/events")
def watering_events(limit: int = Query(default=50, ge=1, le=300), conn=Depends(get_conn)) -> dict[str, Any]:
    rows = conn.execute(
        "SELECT e.*, z.name AS zone_name FROM watering_events e LEFT JOIN zones z ON z.id = e.zone_id "
        "ORDER BY e.started_at DESC, e.id DESC LIMIT ?", (limit,)
    ).fetchall()
    return {"events": [service.serialize_event_row(r) for r in rows]}


@router.get("/commands")
def commands_log(limit: int = Query(default=30, ge=1, le=200), conn=Depends(get_conn)) -> dict[str, Any]:
    rows = conn.execute(
        "SELECT c.*, z.name AS zone_name FROM commands c LEFT JOIN zones z ON z.id = c.zone_id "
        "ORDER BY c.created_at DESC LIMIT ?", (limit,)
    ).fetchall()
    items = []
    for r in rows:
        item = irrigation.serialize_command(dict(r))
        items.append(item)
    return {"commands": items}
