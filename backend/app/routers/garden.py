"""Зоны полива и состав сада («Мой сад»)."""
from __future__ import annotations

from datetime import datetime
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, status

from .. import db, irrigation
from ..db import iso, log_event
from ..library import PlantLibrary
from ..schemas import GardenPlantIn, GardenPlantPatch, ZoneIn, ZonePatch
from .deps import get_conn, get_library, get_now

router = APIRouter(prefix="/api/v1", tags=["garden"])


# ---------- зоны ----------

@router.get("/zones")
def list_zones(request: Request, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    cfg = db.get_watering_config(conn)
    tz_name = db.get_location(conn)["timezone"] if db.get_location(conn) else "Europe/Moscow"
    rows = conn.execute("SELECT * FROM zones ORDER BY sort_order, id").fetchall()
    items = []
    for row in rows:
        zone = dict(row)
        state = irrigation.get_zone_state(conn, zone, now, cfg, tz_name)
        count = conn.execute("SELECT COUNT(*) AS c FROM garden_plants WHERE zone_id = ?", (zone["id"],)).fetchone()["c"]
        device = state.get("device")
        item = dict(zone)
        item.update({
            "auto_enabled": bool(zone["auto_enabled"]),
            "device_name": (device or {}).get("name"),
            "device_online": bool(state["online"]),
            "moisture": state["moisture"],
            "moisture_age_min": state["moisture_age_min"],
            "plants_count": count,
            "active_event": state["active_event"],
            "decision": irrigation.decide_zone(zone, state, None, now, tz_name, cfg),
        })
        items.append(item)
    return {"zones": items}


def _zone_or_404(conn, zone_id: int) -> dict[str, Any]:
    row = conn.execute("SELECT * FROM zones WHERE id = ?", (zone_id,)).fetchone()
    if row is None:
        raise HTTPException(status_code=404, detail="Зона не найдена")
    return dict(row)


def _check_device(conn, device_id: int | None) -> None:
    if device_id is not None:
        row = conn.execute("SELECT id FROM devices WHERE id = ?", (device_id,)).fetchone()
        if row is None:
            raise HTTPException(status_code=422, detail="Указанный контроллер не найден")


@router.post("/zones", status_code=status.HTTP_201_CREATED)
def create_zone(body: ZoneIn, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    _check_device(conn, body.device_id)
    data = body.model_dump()
    data["auto_enabled"] = 1 if data["auto_enabled"] else 0
    cur = conn.execute(
        "INSERT INTO zones(name, device_id, relay_channel, sensor_channel, moisture_min, moisture_target, "
        "pulse_sec, max_daily_sec, window1_start, window1_end, window2_start, window2_end, auto_enabled, "
        "crop_note, sort_order, created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        (data["name"], data["device_id"], data["relay_channel"], data["sensor_channel"], data["moisture_min"],
         data["moisture_target"], data["pulse_sec"], data["max_daily_sec"], data["window1_start"],
         data["window1_end"], data["window2_start"], data["window2_end"], data["auto_enabled"],
         data["crop_note"], data["sort_order"], iso(now)),
    )
    conn.commit()
    zone = _zone_or_404(conn, cur.lastrowid)
    zone["auto_enabled"] = bool(zone["auto_enabled"])
    return {"zone": zone}


@router.patch("/zones/{zone_id}")
def update_zone(zone_id: int, body: ZonePatch, conn=Depends(get_conn)) -> dict[str, Any]:
    zone = _zone_or_404(conn, zone_id)
    patch = body.model_dump(exclude_unset=True)
    if patch.get("clear_device"):
        zone["device_id"] = None
    patch.pop("clear_device", None)
    if "device_id" in patch and patch["device_id"] is not None:
        _check_device(conn, patch["device_id"])
    for key, value in patch.items():
        if value is not None:
            zone[key] = value
    if zone["moisture_target"] < zone["moisture_min"]:
        raise HTTPException(status_code=422, detail="Целевая влажность должна быть не меньше минимальной")
    if "auto_enabled" in patch and patch["auto_enabled"] is not None:
        zone["auto_enabled"] = 1 if patch["auto_enabled"] else 0
    conn.execute(
        "UPDATE zones SET name=?, device_id=?, relay_channel=?, sensor_channel=?, moisture_min=?, moisture_target=?, "
        "pulse_sec=?, max_daily_sec=?, window1_start=?, window1_end=?, window2_start=?, window2_end=?, "
        "auto_enabled=?, crop_note=?, sort_order=? WHERE id=?",
        (zone["name"], zone["device_id"], zone["relay_channel"], zone["sensor_channel"], zone["moisture_min"],
         zone["moisture_target"], zone["pulse_sec"], zone["max_daily_sec"], zone["window1_start"],
         zone["window1_end"], zone["window2_start"], zone["window2_end"], zone["auto_enabled"],
         zone["crop_note"], zone["sort_order"], zone_id),
    )
    conn.commit()
    updated = _zone_or_404(conn, zone_id)
    updated["auto_enabled"] = bool(updated["auto_enabled"])
    return {"zone": updated}


@router.delete("/zones/{zone_id}")
def delete_zone(zone_id: int, conn=Depends(get_conn)) -> dict[str, Any]:
    _zone_or_404(conn, zone_id)
    conn.execute("DELETE FROM zones WHERE id = ?", (zone_id,))
    conn.commit()
    return {"ok": True}


# ---------- растения сада ----------

def _garden_item(library: PlantLibrary, row: dict[str, Any]) -> dict[str, Any]:
    prof = library.get(row["plant_id"]) or {}
    summary = library.summary(prof) if prof else {}
    return {
        "id": row["id"], "plant_id": row["plant_id"], "zone_id": row["zone_id"],
        "zone_name": row.get("zone_name"),
        "nickname": row["nickname"], "planted_on": row["planted_on"],
        "quantity": row["quantity"], "notes": row["notes"], "created_at": row["created_at"],
        "plant": summary,
    }


@router.get("/garden")
def list_garden(conn=Depends(get_conn), library: PlantLibrary = Depends(get_library)) -> dict[str, Any]:
    rows = conn.execute(
        "SELECT gp.*, z.name AS zone_name FROM garden_plants gp LEFT JOIN zones z ON z.id = gp.zone_id ORDER BY gp.id"
    ).fetchall()
    return {"items": [_garden_item(library, dict(r)) for r in rows]}


@router.post("/garden", status_code=status.HTTP_201_CREATED)
def add_garden_plant(body: GardenPlantIn, conn=Depends(get_conn), library: PlantLibrary = Depends(get_library),
                     now: datetime = Depends(get_now)) -> dict[str, Any]:
    if library.get(body.plant_id) is None:
        raise HTTPException(status_code=422, detail="Растение не найдено в библиотеке")
    if body.zone_id is not None:
        _zone_or_404(conn, body.zone_id)
    cur = conn.execute(
        "INSERT INTO garden_plants(plant_id, zone_id, nickname, planted_on, quantity, notes, created_at) "
        "VALUES(?,?,?,?,?,?,?)",
        (body.plant_id, body.zone_id, body.nickname.strip(), body.planted_on or None,
         body.quantity, body.notes.strip(), iso(now)),
    )
    conn.commit()
    row = conn.execute(
        "SELECT gp.*, z.name AS zone_name FROM garden_plants gp LEFT JOIN zones z ON z.id = gp.zone_id WHERE gp.id = ?",
        (cur.lastrowid,),
    ).fetchone()
    return {"item": _garden_item(library, dict(row))}


def _garden_row_or_404(conn, item_id: int) -> dict[str, Any]:
    row = conn.execute("SELECT * FROM garden_plants WHERE id = ?", (item_id,)).fetchone()
    if row is None:
        raise HTTPException(status_code=404, detail="Растение в саду не найдено")
    return dict(row)


@router.patch("/garden/{item_id}")
def update_garden_plant(item_id: int, body: GardenPlantPatch, conn=Depends(get_conn),
                        library: PlantLibrary = Depends(get_library)) -> dict[str, Any]:
    row = _garden_row_or_404(conn, item_id)
    patch = body.model_dump(exclude_unset=True)
    if patch.pop("clear_zone", False):
        row["zone_id"] = None
    if "zone_id" in patch and patch["zone_id"] is not None:
        _zone_or_404(conn, patch["zone_id"])
        row["zone_id"] = patch["zone_id"]
    for key in ("nickname", "planted_on", "quantity", "notes"):
        if key in patch and patch[key] is not None:
            row[key] = patch[key]
    if row["planted_on"] == "":
        row["planted_on"] = None
    conn.execute(
        "UPDATE garden_plants SET zone_id=?, nickname=?, planted_on=?, quantity=?, notes=? WHERE id=?",
        (row["zone_id"], row["nickname"], row["planted_on"], row["quantity"], row["notes"], item_id),
    )
    conn.commit()
    updated = conn.execute(
        "SELECT gp.*, z.name AS zone_name FROM garden_plants gp LEFT JOIN zones z ON z.id = gp.zone_id WHERE gp.id = ?",
        (item_id,),
    ).fetchone()
    return {"item": _garden_item(library, dict(updated))}


@router.delete("/garden/{item_id}")
def delete_garden_plant(item_id: int, conn=Depends(get_conn)) -> dict[str, Any]:
    _garden_row_or_404(conn, item_id)
    conn.execute("DELETE FROM garden_plants WHERE id = ?", (item_id,))
    conn.commit()
    return {"ok": True}
