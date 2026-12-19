"""Настройки приложения: местоположение сада и общие параметры."""
from __future__ import annotations

from datetime import datetime
from typing import Any

from fastapi import APIRouter, Depends

from .. import auth, db
from ..config import VERSION
from ..db import get_watering_config, iso
from ..rules import get_tz
from ..schemas import LocationIn
from .deps import get_conn, get_now

router = APIRouter(prefix="/api/v1", tags=["settings"])


@router.get("/settings")
def get_settings(conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    location = db.get_location(conn)
    tz_name = (location or {}).get("timezone") or "Europe/Moscow"
    return {
        "location": location,
        "watering": get_watering_config(conn),
        "password_set": auth.password_is_set(conn),
        "version": VERSION,
        "now": iso(now),
        "local_time": now.astimezone(get_tz(tz_name)).isoformat(timespec="minutes"),
        "timezone": tz_name,
    }


@router.put("/settings/location")
def put_location(body: LocationIn, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    location = {
        "name": body.name.strip(),
        "lat": round(float(body.lat), 5),
        "lon": round(float(body.lon), 5),
        "timezone": body.timezone,
    }
    db.set_setting(conn, "location", location)
    db.log_event(conn, now, "settings", f"Указано местоположение сада: {location['name']} ({location['lat']}, {location['lon']})")
    conn.commit()
    return {"location": location}
