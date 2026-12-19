"""Проверка полноты и качества библиотеки растений (JSON-данные)."""
from __future__ import annotations

import json
import re
import subprocess
import sys
from pathlib import Path

from app.library import GROUP_IDS, PlantLibrary

ROOT = Path(__file__).resolve().parents[2]
PLANTS_DIR = Path(__file__).resolve().parents[1] / "app" / "data" / "plants"
ANDROID_WEB_DIR = ROOT / "android" / "app" / "src" / "main" / "assets" / "web"
PHOTO_RE = re.compile(r"img/diseases/[a-z0-9_]+\.(jpg|jpeg|png|webp)")

EXPECTED = {
    "fruit_trees": {
        "apple", "pear", "cherry", "plum", "apricot", "peach", "quince", "cherry_plum",
        "sweet_cherry", "walnut", "hazelnut", "sea_buckthorn", "viburnum", "dogwood"},
    "berry_plants": {
        "blackcurrant", "redcurrant", "gooseberry", "raspberry", "blackberry", "honeysuckle",
        "blueberry", "strawberry", "aronia", "elderberry", "gumi", "yoshta", "cranberry"},
    "vines": {
        "grapes", "clematis", "actinidia", "schisandra", "virginia_creeper", "campsis",
        "wisteria", "ivy"},
    "vegetables": {
        "tomato", "cucumber", "pepper", "eggplant", "zucchini", "potato", "carrot", "beet",
        "cabbage", "onion", "garlic", "peas", "pumpkin", "beans", "radish", "turnip", "daikon",
        "leek", "celery", "broccoli", "cauliflower", "corn", "asparagus", "rhubarb"},
    "herbs": {
        "dill", "parsley", "basil", "mint", "thyme", "cilantro", "lettuce", "oregano", "sage",
        "rosemary", "tarragon", "lovage", "chamomile"},
    "ornamental_shrubs": {
        "rose", "hydrangea", "lilac", "spirea", "forsythia", "barberry", "rhododendron",
        "thuja", "juniper", "boxwood", "weigela", "deutzia", "mock_orange", "cotoneaster",
        "hawthorn", "magnolia", "derain", "physocarpus"},
    "perennials": {
        "peony", "phlox", "iris", "hosta", "daylily", "astilbe", "echinacea", "lavender",
        "chrysanthemum", "rudbeckia", "primula", "lily", "tulip", "delphinium", "lupin",
        "heuchera"},
    "annuals": {
        "petunia", "marigolds", "zinnia", "calendula", "nasturtium", "pelargonium",
        "sunflower", "sweet_pea", "lobelia", "begonia", "alyssum", "cosmos"},
}
TOTAL = sum(len(v) for v in EXPECTED.values())
BAD_WORDS = ("lorem", "todo", "tbd", "заглушка", "пример текста")


def _str(v, min_len=1):
    return isinstance(v, str) and len(v.strip()) >= min_len


def _months(v):
    return isinstance(v, list) and all(isinstance(m, int) and 1 <= m <= 12 for m in v)


def test_library_loads_without_errors(library):
    assert library.errors == []
    assert len(library.plants) == TOTAL == 118
    for group, ids in EXPECTED.items():
        actual = {pid for pid, p in library.plants.items() if p["group"] == group}
        assert actual == ids, f"группа {group}: {sorted(actual ^ ids)}"
    assert set(EXPECTED) == GROUP_IDS


def test_groups_have_counts(library):
    groups = {g["id"]: g for g in library.groups()}
    for gid, ids in EXPECTED.items():
        assert groups[gid]["count"] == len(ids)
        assert groups[gid]["name"] and groups[gid]["icon"] and groups[gid]["description"]


def test_every_plant_is_complete_and_consistent(library):
    problems: list[str] = []
    for pid, p in library.plants.items():
        def err(msg):
            problems.append(f"[{pid}] {msg}")

        if not re.fullmatch(r"[a-z][a-z0-9_]*", pid):
            err("id не snake_case")
        if not _str(p.get("name"), 2): err("name")
        if not _str(p.get("latin"), 3): err("latin")
        if not _str(p.get("summary"), 60): err("summary < 60")
        if not _str(p.get("soil"), 20): err("soil < 20")
        if not _str(p.get("ph"), 2): err("ph")
        if not _str(p.get("hardiness_zone"), 1): err("hardiness_zone")
        if p.get("sun") not in ("sun", "partial", "shade"): err("sun")
        water = p.get("water") or {}
        if water.get("need") not in ("low", "medium", "high"): err("water.need")
        if not isinstance(water.get("mm_per_day"), (int, float)) or not 1 <= water["mm_per_day"] <= 8: err("water.mm_per_day")
        if not _str(water.get("notes"), 40): err("water.notes")
        planting = p.get("planting") or {}
        if not _str(planting.get("when"), 4): err("planting.when")
        if not isinstance(planting.get("spacing_cm"), (int, float)) or not 5 <= planting["spacing_cm"] <= 2000: err("planting.spacing_cm")
        if not isinstance(planting.get("depth_cm"), (int, float)) or not 1 <= planting["depth_cm"] <= 300: err("planting.depth_cm")
        if not _str(planting.get("notes"), 20): err("planting.notes")
        if not isinstance(p.get("frost_tolerance_c"), (int, float)) or not -45 <= p["frost_tolerance_c"] <= 5: err("frost_tolerance_c")
        if not isinstance(p.get("heat_sensitive_above_c"), (int, float)) or not 22 <= p["heat_sensitive_above_c"] <= 40: err("heat_sensitive_above_c")
        if p.get("disease_risk") not in ("low", "medium", "high"): err("disease_risk")

        care = p.get("care") or {}
        if not _str(care.get("watering"), 40): err("care.watering")
        pruning = care.get("pruning") or {}
        if not _months(pruning.get("when_months")): err("care.pruning.when_months")
        if not _str(pruning.get("how"), 30): err("care.pruning.how")
        ferts = care.get("fertilizing")
        if not isinstance(ferts, list) or len(ferts) < 3:
            err("care.fertilizing < 3")
        else:
            for i, f in enumerate(ferts):
                if not _months(f.get("months")) or not f.get("months"): err(f"fertilizing[{i}].months")
                if not _str(f.get("what"), 10) or not _str(f.get("why"), 5): err(f"fertilizing[{i}] текст")
        if not _str(care.get("mulching"), 20): err("care.mulching")
        if not _str(care.get("winterizing"), 20): err("care.winterizing")

        seasonal = p.get("seasonal") or []
        if len(seasonal) < 2:
            err("seasonal < 2")
        covered = set()
        for i, block in enumerate(seasonal):
            if not _months(block.get("months")) or not block.get("months"): err(f"seasonal[{i}].months")
            else: covered.update(block["months"])
            tasks = block.get("tasks")
            if not isinstance(tasks, list) or len(tasks) < 2 or not all(_str(t, 12) for t in tasks):
                err(f"seasonal[{i}].tasks")
        if len(covered) < 6:
            err(f"seasonal покрывает только {sorted(covered)}")

        for section, minimum in (("diseases", 3), ("pests", 3)):
            items = p.get(section) or []
            if len(items) < minimum:
                err(f"{section} < {minimum}")
            for i, it in enumerate(items):
                name = it.get("name", "?")
                if not _str(it.get("name"), 3): err(f"{section}[{i}].name")
                if not _str(it.get("symptoms"), 30): err(f"{section}[{i}] {name}: symptoms")
                treatment = it.get("treatment")
                if not isinstance(treatment, list) or len(treatment) < 2 or not all(_str(t, 15) for t in treatment):
                    err(f"{section}[{i}] {name}: treatment")
                else:
                    if "инструкц" not in " ".join(treatment).lower():
                        err(f"{section}[{i}] {name}: нет «по инструкции»")
                prevention = it.get("prevention")
                if not isinstance(prevention, list) or len(prevention) < 2 or not all(_str(t, 10) for t in prevention):
                    err(f"{section}[{i}] {name}: prevention")
                # Фото обязательно для КАЖДОЙ позиции болезни и вредителя (см. также test_every_disease_and_pest_has_photo).
                photo = it.get("photo")
                if not isinstance(photo, str) or not PHOTO_RE.fullmatch(photo):
                    err(f"{section}[{i}] {name}: нет фото (photo должен быть img/diseases/<name>.(jpg|jpeg|png|webp))")
                else:
                    if not (ROOT / "frontend" / photo).is_file():
                        err(f"{section}[{i}] {name}: нет файла frontend/{photo}")
                    if not (ANDROID_WEB_DIR / photo).is_file():
                        err(f"{section}[{i}] {name}: нет файла assets/web/{photo} в Android")
                credit = it.get("credit")
                if not isinstance(credit, str) or not credit.strip():
                    err(f"{section}[{i}] {name}: credit должен быть непустой строкой (автор/лицензия фото)")

        good = p.get("companions_good") or []
        bad = p.get("companions_bad")
        if len([x for x in good if _str(x, 2)]) < 2: err("companions_good")
        if not isinstance(bad, list) or not all(_str(x, 2) for x in bad): err("companions_bad")
        tags = p.get("tags") or []
        if len([x for x in tags if _str(x, 2)]) < 3: err("tags")

        blob = json.dumps(p, ensure_ascii=False).lower()
        for word in BAD_WORDS:
            if word in blob:
                err(f"найден подозрительный текст: {word!r}")

    assert problems == [], "Проблемы в библиотеке:\n" + "\n".join(problems[:80])


def test_library_has_no_duplicate_disease_names_within_plant(library):
    for pid, p in library.plants.items():
        d = [x["name"].strip().lower() for x in p["diseases"]]
        pe = [x["name"].strip().lower() for x in p["pests"]]
        assert len(d) == len(set(d)), f"{pid}: дубли болезней"
        assert len(pe) == len(set(pe)), f"{pid}: дубли вредителей"
        # болезни и вредители не должны пересекаться
        assert not (set(d) & set(pe)), f"{pid}: болезнь и вредитель с одинаковым названием"


def test_every_disease_and_pest_has_photo(library):
    """На КАЖДОЙ позиции болезни и вредителя у всех культур должно быть фото с кредитом и файлом в frontend/assets."""
    credits_md = (ROOT / "frontend" / "img" / "diseases" / "CREDITS.md").read_text(encoding="utf-8")
    total = 0
    used_files: set[str] = set()
    problems: list[str] = []
    for pid, p in library.plants.items():
        for section in ("diseases", "pests"):
            for i, it in enumerate(p.get(section) or []):
                total += 1
                photo = it.get("photo")
                credit = it.get("credit")
                if not isinstance(photo, str) or not PHOTO_RE.fullmatch(photo):
                    problems.append(f"{pid}/{section}[{i}] {it.get('name')}: нет фото")
                    continue
                if not (ROOT / "frontend" / photo).is_file():
                    problems.append(f"{pid}/{section}[{i}] {it.get('name')}: нет файла {photo}")
                if not (ANDROID_WEB_DIR / photo).is_file():
                    problems.append(f"{pid}/{section}[{i}] {it.get('name')}: {photo} не попал в Android-ассеты (sync_assets.py)")
                if not isinstance(credit, str) or not credit.strip():
                    problems.append(f"{pid}/{section}[{i}] {it.get('name')}: нет credit")
                used_files.add(photo)
    for photo in sorted(used_files):
        if Path(photo).name not in credits_md:
            problems.append(f"файл {photo} не указан в CREDITS.md")
    assert problems == [], "Не у всех болезней/вредителей есть фото:\n" + "\n".join(problems[:60])
    assert total == sum(len(p.get("diseases") or []) + len(p.get("pests") or []) for p in library.plants.values())
    assert total >= 834, f"ожидалось не меньше 834 позиций, получено {total}"
    assert len(used_files) >= 50, f"слишком мало уникальных фото: {len(used_files)}"


def _walk_strings(obj):
    if isinstance(obj, str):
        yield obj
    elif isinstance(obj, dict):
        for v in obj.values():
            yield from _walk_strings(v)
    elif isinstance(obj, list):
        for v in obj:
            yield from _walk_strings(v)


def test_recommendations_exclude_unavailable_products(library):
    """Аудит доступности препаратов в рознице РФ (19.12.2026, pesticidy.ru + letto.ru):
    недоступные/незарегистрированные заменены на проверенные доступные ана­логи, старых названий в текстах нет."""
    forbidden = [
        r"Каратэ", r"Актеллик", r"Фалькон", r"Свитч", r"Санмайт", r"Неорон", r"Фундазол", r"Строби(?!л)",
        r"Децис(?:\s+Профи)?", r"Ридомил", r"Топсин-?М", r"Калипсо", r"Маса(?:й|ем|я|ю|е)(?![а-яё])",
        r"Акарин", r"Антихлороз", r"Гром-2(?!М)", r"Гроза(?!-6)", r"Грозы", r"Слизнеед(?!\s+Нео)",
        r"Профилактин(?!\s+Био)", r"Бактофит", r"(?<!Дачник )Максим(?! Дачник)", r"(?<![а-яё])Гром(?![а-яё]|-2М)",
        r"Базудин", r"Тилт", r"Консенто(?! Топ)", r"Круйзер", r"Акробат", r"Боверин", r"Акарой", r"Моспилан",
        r"Стоп-Улитка", r"беномил", r"ТМТД",
    ]
    bad: list[str] = []
    all_text: list[str] = []
    for pid, p in library.plants.items():
        for s in _walk_strings(p):
            if s.startswith("Фото:") or "iNaturalist" in s:
                continue
            all_text.append(s)
            for pat in forbidden:
                for m in re.finditer(pat, s):
                    bad.append(f"{pid}: {m.group(0)!r} — {s[:70]}…")
    assert bad == [], "Найдены препараты, недоступные/не подтверждённые в рознице РФ:\n" + "\n".join(bad[:40])
    full = "\n".join(all_text)
    for needed in ("Кинмикс", "Глиокладин", "Гроза-6", "Слизнеед Нео", "Максим Дачник", "Консенто Топ",
                   "фамоксадон + цимоксанил"):
        assert needed in full, f"нет ожидаемой замены/исправления: {needed}"
    # исправленные скобки действующих веществ у Профит Голд (фамоксадон + цимоксанил)
    for wrong in ("пенконазол + ципроконазол", "пропамокарб гидрохлорид + цимоксанил", "манкоцеб + цимоксанил"):
        assert wrong not in full, f"устаревшая/неверная скобка д.в.: {wrong}"


def test_expected_crop_details(library):
    # ключевые агрономические факты, на которые опирается движок
    assert library.get("apple")["group"] == "fruit_trees"
    assert library.get("tomato")["disease_risk"] == "high"
    assert library.get("basil")["water"]["need"] in ("medium", "high")
    assert library.get("blueberry")["sun"] in ("sun", "partial")
    assert library.get("thuja")["group"] == "ornamental_shrubs"
    for pid, p in library.plants.items():
        assert p["summary"] and p["care"]["watering"] and p["diseases"] and p["pests"], pid


def test_library_summary_shape(library):
    s = library.summary(library.get("apple"))
    for key in ("id", "name", "latin", "group", "summary", "tags", "sun", "water_need", "mm_per_day",
                "hardiness_zone", "disease_risk", "pruning_months", "seasonal_months", "diseases_count",
                "pests_count", "watering", "image_emoji"):
        assert key in s
    assert s["diseases_count"] >= 3 and s["pests_count"] >= 3
    assert s["image_emoji"] == "🌳"


def test_search_supports_multiple_words_and_latin(library):
    both = {p["id"] for p in library.list_plants(q="яблоня парша")}
    assert "apple" in both
    assert all("apple" == pid or library.get(pid) is not None for pid in both)
    # поиск по болезни находит культуры, у которых она встречается
    scab = {p["id"] for p in library.list_plants(q="парша")}
    assert "apple" in scab and len(scab) >= 2
    aphids = {p["id"] for p in library.list_plants(q="тля")}
    assert len(aphids) >= 5
    assert "apple" in {p["id"] for p in library.list_plants(q="Malus domestica")}
    assert library.list_plants(q="") and library.list_plants(group="herbs")
    assert all(p["group"] == "herbs" for p in library.list_plants(group="herbs"))


def test_android_assets_are_in_sync():
    """Android-ассеты (сжатые группы растений + зеркало frontend) совпадают с исходниками."""
    script = ROOT / "scripts" / "sync_assets.py"
    assert script.is_file(), f"нет скрипта {script}"
    proc = subprocess.run(
        [sys.executable, str(script), "--check"],
        cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8", timeout=120,
    )
    assert proc.returncode == 0, (
        "Android-ассеты не синхронизированы — запустите scripts/sync_assets.py\n"
        + proc.stdout + proc.stderr
    )