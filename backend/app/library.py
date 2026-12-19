"""Библиотека растений: загрузка JSON-файлов и справочник групп."""
from __future__ import annotations

import json
from pathlib import Path
from typing import Any

GROUPS: list[dict[str, str]] = [
    {"id": "fruit_trees", "name": "Плодовые деревья", "icon": "🌳",
     "description": "Яблони, груши, косточковые культуры"},
    {"id": "berry_plants", "name": "Ягодные культуры", "icon": "🫐",
     "description": "Смородина, крыжовник, малина, голубика, земляника"},
    {"id": "vines", "name": "Лианы и виноград", "icon": "🍇",
     "description": "Виноград, клематис, актинидия"},
    {"id": "vegetables", "name": "Овощные культуры", "icon": "🥕",
     "description": "Томаты, огурцы, корнеплоды, капуста, картофель"},
    {"id": "herbs", "name": "Зелень и пряные травы", "icon": "🌿",
     "description": "Укроп, петрушка, базилик, мята, салат"},
    {"id": "ornamental_shrubs", "name": "Декоративные кустарники", "icon": "🌹",
     "description": "Розы, гортензии, сирень, хвойные"},
    {"id": "perennials", "name": "Многолетние цветы", "icon": "🌸",
     "description": "Пионы, флоксы, ирисы, хосты, лаванда"},
    {"id": "annuals", "name": "Цветущие однолетники", "icon": "🌺",
     "description": "Петунии, бархатцы, циннии, пеларгонии"},
]
GROUP_IDS = {g["id"] for g in GROUPS}


class LibraryError(RuntimeError):
    pass


class PlantLibrary:
    """Неизменяемый после загрузки справочник растений."""

    def __init__(self, plants: dict[str, dict[str, Any]], errors: list[str] | None = None):
        self.plants = plants
        self.errors = errors or []

    @classmethod
    def load(cls, plants_dir: str | Path) -> "PlantLibrary":
        directory = Path(plants_dir)
        plants: dict[str, dict[str, Any]] = {}
        errors: list[str] = []
        if not directory.is_dir():
            raise LibraryError(f"Каталог библиотеки не найден: {directory}")
        for path in sorted(directory.glob("*.json")):
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, ValueError) as exc:
                errors.append(f"{path.name}: {exc}")
                continue
            if isinstance(data, dict):
                data = data.get("plants", [])
            if not isinstance(data, list):
                errors.append(f"{path.name}: ожидался массив растений")
                continue
            for raw in data:
                if not isinstance(raw, dict):
                    continue
                pid = raw.get("id")
                if not isinstance(pid, str) or not pid:
                    errors.append(f"{path.name}: растение без id")
                    continue
                if pid in plants:
                    errors.append(f"{path.name}: дублирующийся id {pid}")
                    continue
                if raw.get("group") not in GROUP_IDS:
                    errors.append(f"{path.name}: {pid} — неизвестная группа {raw.get('group')!r}")
                    continue
                raw.setdefault("care", {})
                raw.setdefault("diseases", [])
                raw.setdefault("pests", [])
                raw.setdefault("seasonal", [])
                raw.setdefault("tags", [])
                raw.setdefault("companions_good", [])
                raw.setdefault("companions_bad", [])
                plants[pid] = raw
        if not plants:
            raise LibraryError("Библиотека растений пуста: " + "; ".join(errors))
        return cls(plants, errors)

    # ----- выборки -----

    def get(self, plant_id: str) -> dict[str, Any] | None:
        return self.plants.get(plant_id)

    def groups(self) -> list[dict[str, Any]]:
        counts: dict[str, int] = {}
        for p in self.plants.values():
            counts[p["group"]] = counts.get(p["group"], 0) + 1
        result = []
        for g in GROUPS:
            item = dict(g)
            item["count"] = counts.get(g["id"], 0)
            result.append(item)
        return result

    def list_plants(self, group: str | None = None, q: str | None = None) -> list[dict[str, Any]]:
        group_order = {g["id"]: i for i, g in enumerate(GROUPS)}
        query = (q or "").strip().lower()
        items: list[dict[str, Any]] = []
        for p in self.plants.values():
            if group and p.get("group") != group:
                continue
            if query:
                # Поиск по названию, описанию, тегам, уходу, болезням и вредителям (симптомы и лечение).
                parts: list[str] = [
                    str(p.get("name", "")), str(p.get("latin", "")), str(p.get("summary", "")),
                    " ".join(str(t) for t in p.get("tags", [])),
                    str((p.get("care") or {}).get("watering", "")),
                ]
                for section in ("diseases", "pests"):
                    for item in p.get(section) or []:
                        parts.append(str(item.get("name", "")))
                        parts.append(str(item.get("symptoms", "")))
                haystack = " ".join(parts).lower()
                # поддержка нескольких слов через И
                if not all(part in haystack for part in query.split()):
                    continue
            items.append(self.summary(p))
        items.sort(key=lambda x: (group_order.get(x["group"], 99), x["name"]))
        return items

    @staticmethod
    def summary(p: dict[str, Any]) -> dict[str, Any]:
        water = p.get("water") or {}
        care = p.get("care") or {}
        pruning = care.get("pruning") or {}
        return {
            "id": p["id"],
            "name": p.get("name", p["id"]),
            "latin": p.get("latin", ""),
            "group": p.get("group", ""),
            "summary": p.get("summary", ""),
            "tags": p.get("tags", []),
            "sun": p.get("sun", "sun"),
            "water_need": water.get("need", "medium"),
            "mm_per_day": water.get("mm_per_day"),
            "hardiness_zone": p.get("hardiness_zone", ""),
            "frost_tolerance_c": p.get("frost_tolerance_c"),
            "disease_risk": p.get("disease_risk", "medium"),
            "seasonal_months": sorted({m for block in p.get("seasonal", []) for m in block.get("months", [])}),
            "pruning_months": pruning.get("when_months", []),
            "diseases_count": len(p.get("diseases", [])),
            "pests_count": len(p.get("pests", [])),
            "diseases": [str(d.get("name", "")) for d in p.get("diseases", [])],
            "pests": [str(x.get("name", "")) for x in p.get("pests", [])],
            "watering": care.get("watering", ""),
            "image_emoji": GROUP_ICONS.get(p.get("group", ""), "🌱"),
        }


GROUP_ICONS = {
    "fruit_trees": "🌳",
    "berry_plants": "🫐",
    "vines": "🍇",
    "vegetables": "🥕",
    "herbs": "🌿",
    "ornamental_shrubs": "🌹",
    "perennials": "🌸",
    "annuals": "🌺",
}

# Для правил заморозков: критическая температура для активной вегетации/цветения
# (у взрослых растений весной и летом она намного выше зимней морозостойкости).
FROST_ACTIVE_C: dict[str, float] = {
    "apple": -4, "pear": -3, "cherry": -2, "plum": -3, "apricot": -1, "peach": -1,
    "blackcurrant": -3, "redcurrant": -3, "gooseberry": -3, "raspberry": -2,
    "blackberry": -2, "honeysuckle": -4, "blueberry": -3, "strawberry": -1,
    "grapes": -2, "clematis": -2, "actinidia": -2,
    "tomato": 0, "cucumber": 0, "pepper": 1, "eggplant": 1, "zucchini": 0,
    "potato": -1, "carrot": -3, "beet": -2, "cabbage": -3, "onion": -3,
    "garlic": -4, "peas": -2,
    "dill": -2, "parsley": -3, "basil": 2, "mint": -3, "thyme": -2,
    "cilantro": -2, "lettuce": -2,
    "rose": -2, "hydrangea": -1, "lilac": -3, "spirea": -3, "forsythia": -3,
    "barberry": -4, "rhododendron": -3, "thuja": -4,
    "peony": -3, "phlox": -3, "iris": -3, "hosta": -2, "daylily": -3,
    "astilbe": -2, "echinacea": -3, "lavender": -3,
    "petunia": 2, "marigolds": 1, "zinnia": 1, "calendula": -2, "nasturtium": 1,
    "pelargonium": 2,
}
GROUP_FROST_DEFAULT_C: dict[str, float] = {
    "fruit_trees": -3, "berry_plants": -2, "vines": -2, "ornamental_shrubs": -2,
    "perennials": -2, "vegetables": 0, "herbs": -1, "annuals": 1,
}


def frost_active_threshold(plant: dict[str, Any]) -> float:
    """Температура, при которой активные части растения повреждаются заморозком."""
    pid = plant.get("id")
    if pid in FROST_ACTIVE_C:
        return float(FROST_ACTIVE_C[pid])
    return float(GROUP_FROST_DEFAULT_C.get(plant.get("group", ""), -1))


# Коды погоды WMO -> описание (русский) и эмодзи.
WMO_CODES: dict[int, tuple[str, str]] = {
    0: ("Ясно", "☀️"), 1: ("Преимущественно ясно", "🌤️"), 2: ("Переменная облачность", "⛅"),
    3: ("Пасмурно", "☁️"), 45: ("Туман", "🌫️"), 48: ("Туман с изморозью", "🌫️"),
    51: ("Слабая морось", "🌦️"), 53: ("Морось", "🌦️"), 55: ("Сильная морось", "🌧️"),
    56: ("Ледяная морось", "🌧️"), 57: ("Сильная ледяная морось", "🌧️"),
    61: ("Небольшой дождь", "🌦️"), 63: ("Дождь", "🌧️"), 65: ("Сильный дождь", "🌧️"),
    66: ("Ледяной дождь", "🌧️"), 67: ("Сильный ледяной дождь", "🌧️"),
    71: ("Небольшой снег", "🌨️"), 73: ("Снег", "🌨️"), 75: ("Сильный снег", "❄️"),
    77: ("Снежные зёрна", "🌨️"), 80: ("Небольшие ливни", "🌦️"), 81: ("Ливни", "🌧️"),
    82: ("Сильные ливни", "⛈️"), 85: ("Небольшие снегопады", "🌨️"), 86: ("Сильные снегопады", "❄️"),
    95: ("Гроза", "⛈️"), 96: ("Гроза с градом", "⛈️"), 99: ("Сильная гроза с градом", "⛈️"),
}


def weather_code_info(code: Any) -> tuple[str, str]:
    try:
        return WMO_CODES.get(int(code), ("Погода", "🌡️"))
    except (TypeError, ValueError):
        return ("Погода", "🌡️")


def plant_short_name(plant: dict[str, Any]) -> str:
    return str(plant.get("name") or plant.get("id") or "")
