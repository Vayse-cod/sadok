"""Рекомендации, журнал ухода и события."""
from __future__ import annotations

from datetime import datetime
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status

from .. import db, service
from ..db import iso, parse_dt
from ..library import PlantLibrary
from ..schemas import AdviceCompleteIn, CareLogIn
from .deps import get_conn, get_library, get_now

router = APIRouter(prefix="/api/v1", tags=["advice"])

DONE_KIND_BY_CATEGORY = {
    "frost": "cover", "shelter": "cover", "disease": "treatment", "pest": "treatment",
    "feeding": "feeding", "pruning": "pruning",
}


@router.get("/advice")
def advice(request: Request, conn=Depends(get_conn), library: PlantLibrary = Depends(get_library),
           now: datetime = Depends(get_now)) -> dict[str, Any]:
    return service.advice_payload(conn, library, request.app.state.settings, now)


@router.post("/advice/complete", status_code=status.HTTP_201_CREATED)
def complete_advice(body: AdviceCompleteIn, conn=Depends(get_conn), library: PlantLibrary = Depends(get_library),
                    now: datetime = Depends(get_now)) -> dict[str, Any]:
    kind = DONE_KIND_BY_CATEGORY.get(body.category)
    if kind is None:
        raise HTTPException(status_code=422, detail="Эту рекомендацию нельзя отметить выполненной")
    ids = [pid for pid in dict.fromkeys(body.plant_ids) if library.get(pid) is not None]
    if body.plant_ids and not ids:
        raise HTTPException(status_code=422, detail="Растения не найдены в библиотеке")
    if not ids:
        ids = [None]
    entries = []
    for pid in ids:
        cur = conn.execute(
            "INSERT INTO care_log(kind, title, plant_id, zone_id, product, note, ts) VALUES(?,?,?,?,?,?,?)",
            (kind, body.title.strip(), pid, body.zone_id, body.product.strip(),
             "Отмечено из рекомендации", iso(now)),
        )
        entries.append(dict(conn.execute("SELECT * FROM care_log WHERE id = ?", (cur.lastrowid,)).fetchone()))
    conn.commit()
    return {"created": len(entries), "entries": entries}


@router.get("/care-log")
def list_care_log(limit: int = Query(default=50, ge=1, le=300), conn=Depends(get_conn),
                  library: PlantLibrary = Depends(get_library)) -> dict[str, Any]:
    rows = conn.execute(
        "SELECT cl.*, z.name AS zone_name FROM care_log cl LEFT JOIN zones z ON z.id = cl.zone_id "
        "ORDER BY cl.ts DESC, cl.id DESC LIMIT ?", (limit,)
    ).fetchall()
    items = []
    for row in rows:
        item = dict(row)
        prof = library.get(item["plant_id"]) if item.get("plant_id") else None
        item["plant_name"] = prof.get("name") if prof else None
        items.append(item)
    return {"items": items}


@router.post("/care-log", status_code=status.HTTP_201_CREATED)
def add_care_log(body: CareLogIn, conn=Depends(get_conn), library: PlantLibrary = Depends(get_library),
                 now: datetime = Depends(get_now)) -> dict[str, Any]:
    if body.plant_id and library.get(body.plant_id) is None:
        raise HTTPException(status_code=422, detail="Растение не найдено в библиотеке")
    if body.zone_id is not None:
        if conn.execute("SELECT id FROM zones WHERE id = ?", (body.zone_id,)).fetchone() is None:
            raise HTTPException(status_code=422, detail="Зона не найдена")
    ts = now
    if body.ts:
        try:
            ts = parse_dt(body.ts)
        except ValueError as exc:
            raise HTTPException(status_code=422, detail="Некорректная дата в поле ts") from exc
    cur = conn.execute(
        "INSERT INTO care_log(kind, title, plant_id, zone_id, product, note, ts) VALUES(?,?,?,?,?,?,?)",
        (body.kind, body.title.strip(), body.plant_id, body.zone_id, body.product.strip(), body.note.strip(), iso(ts)),
    )
    conn.commit()
    entry = dict(conn.execute("SELECT * FROM care_log WHERE id = ?", (cur.lastrowid,)).fetchone())
    return {"entry": entry}


@router.delete("/care-log/{entry_id}")
def delete_care_log(entry_id: int, conn=Depends(get_conn)) -> dict[str, Any]:
    if conn.execute("SELECT id FROM care_log WHERE id = ?", (entry_id,)).fetchone() is None:
        raise HTTPException(status_code=404, detail="Запись журнала не найдена")
    conn.execute("DELETE FROM care_log WHERE id = ?", (entry_id,))
    conn.commit()
    return {"ok": True}


@router.get("/events")
def list_events(limit: int = Query(default=50, ge=1, le=300), conn=Depends(get_conn)) -> dict[str, Any]:
    rows = conn.execute("SELECT * FROM events ORDER BY id DESC LIMIT ?", (limit,)).fetchall()
    return {"events": db.rows_to_dicts(rows)}
