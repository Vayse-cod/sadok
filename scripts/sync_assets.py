#!/usr/bin/env python3
"""Сборка Android-ассетов из исходников: библиотека растений (gzip + index.json)
и зеркало веб-интерфейса frontend/ -> assets/web/.

Запуск (из любой директории):
    python scripts/sync_assets.py          # пересобрать ассеты
    python scripts/sync_assets.py --check  # только проверить синхронность (код 1, если расходятся)

Только стандартная библиотека Python 3.12.
"""
from __future__ import annotations

import argparse
import gzip
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PLANTS_SRC = ROOT / "backend" / "app" / "data" / "plants"
FRONTEND_SRC = ROOT / "frontend"
ASSETS_DIR = ROOT / "android" / "app" / "src" / "main" / "assets"
PLANTS_DST = ASSETS_DIR / "plants"
WEB_DST = ASSETS_DIR / "web"
AGRO_DST = ASSETS_DIR / "agro"
AGRO_CROPS_NAME = "crops_ru.json"
AGRO_REQ_SRC = ROOT / "backend" / "app" / "data" / "agro_requirements.json"

GROUP_IDS = {
    "fruit_trees", "berry_plants", "southern_crops", "vines", "vegetables", "field_crops",
    "herbs", "ornamental_shrubs", "conifers", "perennials", "annuals", "houseplants",
}

# Названия групп для ассета знаний агронома (agro/crops_ru.json).
GROUP_NAMES = {
    "fruit_trees": "Плодовые деревья",
    "berry_plants": "Ягодные культуры",
    "southern_crops": "Южные культуры",
    "vines": "Лианы и виноград",
    "vegetables": "Овощные культуры",
    "field_crops": "Полевые культуры",
    "herbs": "Зелень и пряные травы",
    "ornamental_shrubs": "Декоративные кустарники",
    "conifers": "Хвойные растения",
    "perennials": "Многолетние цветы",
    "annuals": "Цветущие однолетники",
    "houseplants": "Комнатные растения",
}
GROUP_ORDER = list(GROUP_NAMES)


class SyncError(RuntimeError):
    pass


def build_plants_outputs() -> dict[str, bytes]:
    """Вернуть {имя_файла: байты} для assets/plants (группы .jsonz = gzip + index.json)."""
    if not PLANTS_SRC.is_dir():
        raise SyncError(f"не найдена директория с растениями: {PLANTS_SRC}")
    sources = sorted(PLANTS_SRC.glob("*.json"), key=lambda p: p.name)
    outputs: dict[str, bytes] = {}
    files_map: dict[str, str] = {}
    counts: dict[str, int] = {}
    plant_group: dict[str, str] = {}
    seen_group_files: dict[str, str] = {}

    for path in sources:
        raw = path.read_bytes()
        try:
            data = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, ValueError) as exc:
            raise SyncError(f"{path.name}: некорректный JSON: {exc}") from exc
        if path.name == "index.json" and not isinstance(data, list):
            continue
        if not isinstance(data, list):
            raise SyncError(f"{path.name}: ожидался JSON-массив растений")
        if not data:
            raise SyncError(f"{path.name}: пустой список растений")

        group_ids: set[str] = set()
        for i, plant in enumerate(data):
            if not isinstance(plant, dict):
                raise SyncError(f"{path.name}[{i}]: элемент не объект")
            pid = plant.get("id")
            if not isinstance(pid, str) or not pid.strip():
                raise SyncError(f"{path.name}[{i}]: пустой или отсутствующий id")
            group = plant.get("group")
            if group not in GROUP_IDS:
                raise SyncError(f"{path.name}: {pid}: неизвестная группа {group!r}")
            if pid in plant_group:
                raise SyncError(f"{path.name}: дублирующийся id {pid!r}")
            plant_group[pid] = group
            group_ids.add(group)
        if len(group_ids) != 1:
            raise SyncError(f"{path.name}: растения из нескольких групп: {sorted(group_ids)}")
        group_id = next(iter(group_ids))
        if group_id in seen_group_files:
            raise SyncError(
                f"{path.name}: группа {group_id!r} уже описана в {seen_group_files[group_id]}"
            )
        seen_group_files[group_id] = path.name
        # Расширение .jsonz (не .gz!): Android Gradle Plugin при сборке сам распаковывает
        # ассеты с суффиксом .gz и убирает его, из-за чего GZIPInputStream не находит файл.
        # Кастомный суффикс .jsonz упаковывается в APK как есть (внутри — обычный gzip).
        out_name = path.name + "z"
        outputs[out_name] = gzip.compress(raw, compresslevel=9, mtime=0)
        files_map[group_id] = out_name
        counts[group_id] = len(data)

    index = {
        "format": 2,
        "files": files_map,
        "counts": counts,
        "plant_group": plant_group,
        "errors": [],
        "total": sum(counts.values()),
    }
    outputs["index.json"] = (json.dumps(index, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    return outputs


def build_agro_crops_output() -> bytes:
    """Знания агронома по всем культурам библиотеки (assets/agro/crops_ru.json).

    Строится из тех же JSON растений, что и библиотека: карточка культуры, уход, подкормки,
    сезонные работы, болезни/вредители с лечением и профилактикой + привязка к классам
    фото-модели (photo_classes) для 14 распознаваемых культур.
    """
    sources = sorted(PLANTS_SRC.glob("*.json"), key=lambda p: p.name)
    plants: list[dict] = []
    for path in sources:
        data = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(data, list):
            plants.extend(data)
    labels_by_plant: dict[str, list[str]] = {}
    classes_path = AGRO_DST / "classes_ru.json"
    if classes_path.is_file():
        for c in json.loads(classes_path.read_text(encoding="utf-8")):
            pid = c.get("plant_id")
            if pid:
                labels_by_plant.setdefault(pid, []).append(c["label"])
    req_crops: dict = {}
    if AGRO_REQ_SRC.is_file():
        req_crops = json.loads(AGRO_REQ_SRC.read_text(encoding="utf-8")).get("crops", {})

    def ph_label(pmin: float | None, pmax: float | None) -> str:
        if pmin is None or pmax is None:
            return ""
        mid = (pmin + pmax) / 2.0
        if mid < 5.6:
            return "кислая"
        if mid < 6.4:
            return "слабокислая"
        if mid < 7.3:
            return "нейтральная"
        if mid < 8.0:
            return "слабощелочная"
        return "щелочная"

    def requirements_for(p: dict) -> dict | None:
        r = req_crops.get(p.get("id", ""))
        if not r:
            return None
        water = p.get("water") or {}
        return {
            "ph_min": r.get("ph_min"), "ph_max": r.get("ph_max"),
            "ph_label": ph_label(r.get("ph_min"), r.get("ph_max")),
            "moisture_need": water.get("need", ""),
            "drainage": r.get("drainage", ""),
            "drought_tolerance": r.get("drought_tolerance", ""),
            "waterlogging_tolerance": r.get("waterlogging_tolerance", ""),
            "wind_tolerance": r.get("wind_tolerance", ""),
            "frost_c": p.get("frost_tolerance_c"),
            "heat_c": p.get("heat_sensitive_above_c"),
            "moisture_note": r.get("moisture_note", ""),
            "weather_note": r.get("weather_note", ""),
            "care_tip": r.get("care_tip", ""),
            "subtypes": list(r.get("subtypes", [])),
        }

    def issue(it: dict) -> dict:
        return {
            "name": it.get("name", ""),
            "symptoms": it.get("symptoms", ""),
            "treatment": list(it.get("treatment", [])),
            "prevention": list(it.get("prevention", [])),
            "photo": it.get("photo", ""),
        }

    def sort_key(p: dict) -> int:
        g = p.get("group")
        return GROUP_ORDER.index(g) if g in GROUP_ORDER else len(GROUP_ORDER)

    crops = []
    for p in sorted(plants, key=sort_key):
        care = p.get("care", {})
        crops.append({
            "id": p.get("id", ""),
            "name": p.get("name", ""),
            "latin": p.get("latin", ""),
            "group": p.get("group", ""),
            "group_name": GROUP_NAMES.get(p.get("group", ""), p.get("group", "")),
            "summary": p.get("summary", ""),
            "photo": p.get("photo", ""),
            "photo_credit": p.get("photo_credit", ""),
            "photo_classes": labels_by_plant.get(p.get("id", ""), []),
            "requirements": requirements_for(p),
            "care": {
                "watering": care.get("watering", ""),
                "pruning": care.get("pruning", {"when_months": [], "how": ""}),
                "mulching": care.get("mulching", ""),
                "winterizing": care.get("winterizing", ""),
            },
            "feeding": list(care.get("fertilizing", [])),
            "seasonal": list(p.get("seasonal", [])),
            "diseases": [issue(x) for x in p.get("diseases", [])],
            "pests": [issue(x) for x in p.get("pests", [])],
        })
    payload = {"format": "sadok-agro-crops/1", "total": len(crops), "crops": crops}
    return (json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")


def build_web_outputs() -> dict[str, bytes]:
    """Вернуть {относительный posix-путь: байты} для зеркала frontend/."""
    if not FRONTEND_SRC.is_dir():
        raise SyncError(f"не найдена директория frontend: {FRONTEND_SRC}")
    outputs: dict[str, bytes] = {}
    for path in sorted(FRONTEND_SRC.rglob("*")):
        if path.is_file():
            rel = path.relative_to(FRONTEND_SRC).as_posix()
            outputs[rel] = path.read_bytes()
    return outputs


def _disk_files(directory: Path) -> dict[str, Path]:
    if not directory.is_dir():
        return {}
    return {
        p.relative_to(directory).as_posix(): p
        for p in directory.rglob("*")
        if p.is_file()
    }


def _remove_stale(directory: Path, expected: set[str]) -> int:
    removed = 0
    on_disk = _disk_files(directory)
    for rel, path in on_disk.items():
        if rel not in expected:
            path.unlink()
            removed += 1
    # подчистить опустевшие каталоги
    if directory.is_dir():
        for d in sorted((p for p in directory.rglob("*") if p.is_dir()), reverse=True):
            try:
                d.rmdir()
            except OSError:
                pass
    return removed


def write_outputs(directory: Path, outputs: dict[str, bytes]) -> tuple[int, int]:
    directory.mkdir(parents=True, exist_ok=True)
    removed = _remove_stale(directory, set(outputs))
    written = 0
    for rel, data in outputs.items():
        path = directory / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        if path.is_file() and path.read_bytes() == data:
            continue
        path.write_bytes(data)
        written += 1
    return written, removed


def check_outputs(directory: Path, outputs: dict[str, bytes], label: str,
                  problems: list[str]) -> None:
    on_disk = _disk_files(directory)
    expected = set(outputs)
    actual = set(on_disk)
    for rel in sorted(expected - actual):
        problems.append(f"{label}: отсутствует {rel}")
    for rel in sorted(actual - expected):
        problems.append(f"{label}: лишний файл {rel}")
    for rel in sorted(expected & actual):
        if on_disk[rel].read_bytes() != outputs[rel]:
            problems.append(f"{label}: устарел {rel}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Синхронизация ассетов Android с исходниками")
    parser.add_argument("--check", action="store_true",
                        help="не записывать файлы, только проверить синхронность")
    args = parser.parse_args(argv)

    try:
        plants = build_plants_outputs()
        web = build_web_outputs()
        agro_crops = build_agro_crops_output()
    except SyncError as exc:
        print(f"Ошибка синхронизации ассетов: {exc}", file=sys.stderr)
        return 2

    groups = len([k for k in plants if k != "index.json"])
    agro_path = AGRO_DST / AGRO_CROPS_NAME
    agro_total = json.loads(agro_crops.decode("utf-8")).get("total", 0)
    if args.check:
        problems: list[str] = []
        check_outputs(PLANTS_DST, plants, "assets/plants", problems)
        check_outputs(WEB_DST, web, "assets/web", problems)
        if not agro_path.is_file() or agro_path.read_bytes() != agro_crops:
            problems.append(f"assets/agro/{AGRO_CROPS_NAME}: устарел или отсутствует")
        if problems:
            print("Ассеты не синхронизированы (запустите scripts/sync_assets.py):", file=sys.stderr)
            for line in problems[:30]:
                print(f"  - {line}", file=sys.stderr)
            if len(problems) > 30:
                print(f"  ... ещё {len(problems) - 30}", file=sys.stderr)
            return 1
        print(f"Ассеты в синхроне: {groups} групп растений, {agro_total} культур в знаниях агронома, {len(web)} файлов веб-зеркала")
        return 0

    pw, pr = write_outputs(PLANTS_DST, plants)
    ww, wr = write_outputs(WEB_DST, web)
    AGRO_DST.mkdir(parents=True, exist_ok=True)
    agro_changed = not agro_path.is_file() or agro_path.read_bytes() != agro_crops
    if agro_changed:
        agro_path.write_bytes(agro_crops)
    print(
        f"Ассеты синхронизированы: растения — записано {pw}, удалено устаревших {pr}; "
        f"web — записано {ww}, удалено устаревших {wr}; "
        f"знания агронома — {agro_total} культур ({'обновлено' if agro_changed else 'без изменений'})"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
