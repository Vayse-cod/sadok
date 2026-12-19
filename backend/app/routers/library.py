"""Библиотека растений."""
from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query

from ..library import GROUP_ICONS, PlantLibrary
from .deps import get_library

router = APIRouter(prefix="/api/v1", tags=["library"])


@router.get("/library/groups")
def library_groups(library: PlantLibrary = Depends(get_library)) -> dict[str, Any]:
    return {"groups": library.groups()}


@router.get("/library/plants")
def library_plants(
    group: str | None = Query(default=None),
    q: str | None = Query(default=None, max_length=100),
    library: PlantLibrary = Depends(get_library),
) -> dict[str, Any]:
    items = library.list_plants(group=group, q=q)
    return {"plants": items, "total": len(items)}


@router.get("/library/plants/{plant_id}")
def library_plant(plant_id: str, library: PlantLibrary = Depends(get_library)) -> dict[str, Any]:
    plant = library.get(plant_id)
    if plant is None:
        raise HTTPException(status_code=404, detail="Растение не найдено в библиотеке")
    groups = {g["id"]: g for g in library.groups()}
    g = groups.get(plant.get("group", ""), {})
    result = dict(plant)
    result["group_name"] = g.get("name", plant.get("group"))
    result["group_icon"] = g.get("icon", "🌱")
    result["image_emoji"] = GROUP_ICONS.get(plant.get("group", ""), "🌱")
    return result
