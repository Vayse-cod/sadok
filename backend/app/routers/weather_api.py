"""Погода и геокодинг."""
from __future__ import annotations

from datetime import datetime
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request

from .. import db
from ..weather import WeatherError, enrich_weather, geocode, get_weather
from .deps import get_conn, get_now

router = APIRouter(prefix="/api/v1", tags=["weather"])


def _weather_response(request: Request, conn, now: datetime, force: bool) -> dict[str, Any]:
    settings = request.app.state.settings
    location = db.get_location(conn)
    if location is None:
        raise HTTPException(status_code=400, detail="Сначала укажите местоположение сада в настройках")
    payload, info = get_weather(
        conn, location, now, settings.weather_ttl_sec, settings.weather_http_timeout_sec, force=force
    )
    if payload is None:
        raise HTTPException(status_code=502, detail=info.get("error") or "Не удалось получить прогноз погоды")
    result = enrich_weather(payload)
    result["stale"] = bool(info.get("stale"))
    result["source"] = info.get("source")
    result["location"] = {
        "name": location.get("name"), "lat": location.get("lat"), "lon": location.get("lon"),
        "timezone": location.get("timezone"),
    }
    result["now"] = db.iso(now)
    result["error"] = info.get("error")
    return result


@router.get("/weather")
def weather(request: Request, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    return _weather_response(request, conn, now, force=False)


@router.post("/weather/refresh")
def weather_refresh(request: Request, conn=Depends(get_conn), now: datetime = Depends(get_now)) -> dict[str, Any]:
    return _weather_response(request, conn, now, force=True)


@router.get("/geocode")
def geocode_search(
    request: Request,
    q: str = Query(min_length=2, max_length=120),
) -> dict[str, Any]:
    try:
        results = geocode(q, timeout=request.app.state.settings.weather_http_timeout_sec)
    except WeatherError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    return {"results": results}
