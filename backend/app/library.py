"""Библиотека растений: загрузка JSON-файлов и справочник групп."""
from __future__ import annotations

import json
import threading
from collections import OrderedDict
from pathlib import Path
from typing import Any

GROUPS: list[dict[str, str]] = [
    {"id": "fruit_trees", "name": "Плодовые деревья", "icon": "🌳",
     "description": "Яблони, груши, косточковые культуры"},
    {"id": "berry_plants", "name": "Ягодные культуры", "icon": "🫐",
     "description": "Смородина, крыжовник, малина, голубика, земляника"},
    {"id": "southern_crops", "name": "Южные культуры", "icon": "🍊",
     "description": "Хурма, гранат, инжир, цитрусы, маслина, фейхоа"},
    {"id": "vines", "name": "Лианы и виноград", "icon": "🍇",
     "description": "Виноград, клематис, актинидия"},
    {"id": "vegetables", "name": "Овощные культуры", "icon": "🥕",
     "description": "Томаты, огурцы, корнеплоды, капуста, бахчевые, бобовые"},
    {"id": "field_crops", "name": "Полевые культуры", "icon": "🌾",
     "description": "Зерновые, зернобобовые, масличные, технические и кормовые"},
    {"id": "herbs", "name": "Зелень и пряные травы", "icon": "🌿",
     "description": "Укроп, петрушка, базилик, мята, салат"},
    {"id": "ornamental_shrubs", "name": "Декоративные кустарники", "icon": "🌹",
     "description": "Розы, гортензии, сирень, барбарис, рододендрон"},
    {"id": "conifers", "name": "Хвойные растения", "icon": "🌲",
     "description": "Ели, сосны, можжевельники, туи, пихты, лиственницы, тис"},
    {"id": "perennials", "name": "Многолетние цветы", "icon": "🌸",
     "description": "Пионы, флоксы, ирисы, хосты, лаванда"},
    {"id": "annuals", "name": "Цветущие однолетники", "icon": "🌺",
     "description": "Петунии, бархатцы, циннии, пеларгонии"},
    {"id": "houseplants", "name": "Комнатные растения", "icon": "🪴",
     "description": "Фикус, монстера, орхидеи, сансевиерия, суккуленты"},
]
GROUP_IDS = {g["id"] for g in GROUPS}


class LibraryError(RuntimeError):
    pass


class PlantLibrary:
    """Ленивый справочник растений.

    При создании читается только лёгкий индекс (id -> группа/файл, счётчики, ошибки).
    Содержимое групп парсится с диска по требованию и кэшируется (LRU на 2 группы).
    """

    CACHE_SIZE = 2

    def __init__(self, directory: str | Path):
        self._dir = Path(directory)
        self._lock = threading.RLock()
        self._index_built = False
        self._plant_files: dict[str, tuple[str, str]] = {}  # id -> (group, file name)
        self._group_files: dict[str, list[str]] = {}  # group -> [file name, ...]
        self._group_order: list[str] = []
        self._counts: dict[str, int] = {}
        self._errors: list[str] = []
        self._cache: OrderedDict[str, dict[str, dict[str, Any]]] = OrderedDict()

    @classmethod
    def load(cls, plants_dir: str | Path) -> "PlantLibrary":
        directory = Path(plants_dir)
        if not directory.is_dir():
            raise LibraryError(f"Каталог библиотеки не найден: {directory}")
        return cls(directory)

    # ----- индекс и ленивая загрузка -----

    def _build_index(self) -> None:
        """Построить лёгкий индекс, не сохраняя сами растения."""
        errors: list[str] = []
        plant_files: dict[str, tuple[str, str]] = {}
        group_files: dict[str, list[str]] = {}
        group_order: list[str] = []
        counts: dict[str, int] = {}
        for path in sorted(self._dir.glob("*.json")):
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, ValueError) as exc:
                errors.append(f"{path.name}: {exc}")
                continue
            if path.name == "index.json" and not isinstance(data, list):
                # служебный индекс Android-ассетов не является файлом растений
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
                if pid in plant_files:
                    errors.append(f"{path.name}: дублирующийся id {pid}")
                    continue
                group = raw.get("group")
                if group not in GROUP_IDS:
                    errors.append(f"{path.name}: {pid} — неизвестная группа {group!r}")
                    continue
                plant_files[pid] = (group, path.name)
                files = group_files.setdefault(group, [])
                if group not in group_order:
                    group_order.append(group)
                if path.name not in files:
                    files.append(path.name)
                counts[group] = counts.get(group, 0) + 1
        if not plant_files:
            raise LibraryError("Библиотека растений пуста: " + "; ".join(errors))
        self._plant_files = plant_files
        self._group_files = group_files
        self._group_order = group_order
        self._counts = counts
        self._errors = errors
        self._index_built = True

    def _ensure_index(self) -> None:
        if self._index_built:
            return
        with self._lock:
            if not self._index_built:
                self._build_index()

    def _load_group(self, group: str) -> dict[str, dict[str, Any]]:
        """Загрузить группу из кэша или с диска (вызывается под self._lock)."""
        cached = self._cache.get(group)
        if cached is not None:
            self._cache.move_to_end(group)
            return cached
        plants: dict[str, dict[str, Any]] = {}
        for fname in self._group_files.get(group, []):
            path = self._dir / fname
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, ValueError) as exc:
                self._errors.append(f"{fname}: {exc}")
                continue
            if isinstance(data, dict):
                data = data.get("plants", [])
            if not isinstance(data, list):
                self._errors.append(f"{fname}: ожидался массив растений")
                continue
            for raw in data:
                if not isinstance(raw, dict):
                    continue
                pid = raw.get("id")
                if not isinstance(pid, str) or not pid:
                    continue
                if self._plant_files.get(pid) != (group, fname) or pid in plants:
                    continue
                raw.setdefault("care", {})
                raw.setdefault("diseases", [])
                raw.setdefault("pests", [])
                raw.setdefault("seasonal", [])
                raw.setdefault("tags", [])
                raw.setdefault("companions_good", [])
                raw.setdefault("companions_bad", [])
                plants[pid] = raw
        self._cache[group] = plants
        self._cache.move_to_end(group)
        while len(self._cache) > self.CACHE_SIZE:
            self._cache.popitem(last=False)
        return plants

    # ----- свойства -----

    @property
    def errors(self) -> list[str]:
        self._ensure_index()
        with self._lock:
            return self._errors

    @property
    def total_count(self) -> int:
        self._ensure_index()
        return len(self._plant_files)

    @property
    def count(self) -> int:
        return self.total_count

    @property
    def plants(self) -> dict[str, dict[str, Any]]:
        """Совместимость: все растения одним словарём (лениво загружает все группы)."""
        self._ensure_index()
        with self._lock:
            merged: dict[str, dict[str, Any]] = {}
            for group in self._group_order:
                merged.update(self._load_group(group))
            return merged

    # ----- выборки -----

    def get(self, plant_id: str) -> dict[str, Any] | None:
        self._ensure_index()
        with self._lock:
            entry = self._plant_files.get(plant_id)
            if entry is None:
                return None
            return self._load_group(entry[0]).get(plant_id)

    def groups(self) -> list[dict[str, Any]]:
        self._ensure_index()
        with self._lock:
            counts = self._counts
            result = []
            for g in GROUPS:
                item = dict(g)
                item["count"] = counts.get(g["id"], 0)
                result.append(item)
            return result

    def list_plants(self, group: str | None = None, q: str | None = None) -> list[dict[str, Any]]:
        self._ensure_index()
        group_order = {g["id"]: i for i, g in enumerate(GROUPS)}
        query = (q or "").strip().lower()
        words = query.split() if query else []
        if group:
            if group not in GROUP_IDS or group not in self._group_files:
                return []
            group_ids = [group]
        else:
            with self._lock:
                group_ids = list(self._group_order)
        items: list[dict[str, Any]] = []
        for gid in group_ids:
            with self._lock:
                # копия значений: после снятия блокировки кэш может вытеснить группу
                plants = list(self._load_group(gid).values())
            for p in plants:
                if group and p.get("group") != group:
                    continue
                if words:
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
                    if not all(part in haystack for part in words):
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
            "photo": p.get("photo", ""),
            "photo_credit": p.get("photo_credit", ""),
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
    "southern_crops": "🍊",
    "field_crops": "🌾",
    "conifers": "🌲",
    "houseplants": "🪴",
}

# Для правил заморозков: критическая температура для активной вегетации/цветения
# (у взрослых растений весной и летом она намного выше зимней морозостойкости).
FROST_ACTIVE_C: dict[str, float] = {
    "apple": -4, "pear": -3, "cherry": -2, "plum": -3, "apricot": -1, "peach": -1,
    "blackcurrant": -3, "redcurrant": -3, "gooseberry": -3, "raspberry": -2, "blackberry": -2, "honeysuckle": -4,
    "blueberry": -3, "strawberry": -1, "grapes": -2, "clematis": -2, "actinidia": -2, "tomato": 0,
    "cucumber": 0, "pepper": 1, "eggplant": 1, "zucchini": 0, "potato": -1, "carrot": -3,
    "beet": -2, "cabbage": -3, "onion": -3, "garlic": -4, "peas": -2, "dill": -2,
    "parsley": -3, "basil": 2, "mint": -3, "thyme": -2, "cilantro": -2, "lettuce": -2,
    "rose": -2, "hydrangea": -1, "lilac": -3, "spirea": -3, "forsythia": -3, "barberry": -4,
    "rhododendron": -3, "thuja": -4, "peony": -3, "phlox": -3, "iris": -3, "hosta": -2,
    "daylily": -3, "astilbe": -2, "echinacea": -3, "lavender": -3, "petunia": 2, "marigolds": 1,
    "zinnia": 1, "calendula": -2, "nasturtium": 1, "pelargonium": 2, "quince": -2, "cherry_plum": -2,
    "sweet_cherry": -2, "walnut": -2, "hazelnut": -3, "sea_buckthorn": -3, "viburnum": -3, "dogwood": -3,
    "aronia": -3, "elderberry": -2, "gumi": -3, "yoshta": -3, "cranberry": -2, "schisandra": -2,
    "virginia_creeper": -3, "campsis": -1, "wisteria": -1, "ivy": -1, "juniper": -4, "boxwood": -2,
    "weigela": -2, "deutzia": -2, "mock_orange": -3, "cotoneaster": -3, "hawthorn": -3, "magnolia": -1,
    "derain": -3, "physocarpus": -4, "pumpkin": 0, "beans": 0, "radish": -3, "turnip": -3,
    "daikon": -3, "leek": -3, "celery": -1, "broccoli": -2, "cauliflower": -1, "corn": 1,
    "asparagus": -3, "rhubarb": -4, "oregano": -3, "sage": -3, "rosemary": 0, "tarragon": -3,
    "lovage": -3, "chamomile": -3, "chrysanthemum": -2, "rudbeckia": -3, "primula": -3, "lily": -3,
    "tulip": -4, "delphinium": -3, "lupin": -4, "heuchera": -3, "sunflower": 0, "sweet_pea": -1,
    "lobelia": 1, "begonia": 1, "alyssum": -1, "cosmos": 0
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
