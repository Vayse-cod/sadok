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

GROUP_IDS = {
    "fruit_trees", "berry_plants", "vines", "vegetables",
    "herbs", "ornamental_shrubs", "perennials", "annuals",
}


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
    except SyncError as exc:
        print(f"Ошибка синхронизации ассетов: {exc}", file=sys.stderr)
        return 2

    groups = len([k for k in plants if k != "index.json"])
    if args.check:
        problems: list[str] = []
        check_outputs(PLANTS_DST, plants, "assets/plants", problems)
        check_outputs(WEB_DST, web, "assets/web", problems)
        if problems:
            print("Ассеты не синхронизированы (запустите scripts/sync_assets.py):", file=sys.stderr)
            for line in problems[:30]:
                print(f"  - {line}", file=sys.stderr)
            if len(problems) > 30:
                print(f"  ... ещё {len(problems) - 30}", file=sys.stderr)
            return 1
        print(f"Ассеты в синхроне: {groups} групп растений, {len(web)} файлов веб-зеркала")
        return 0

    pw, pr = write_outputs(PLANTS_DST, plants)
    ww, wr = write_outputs(WEB_DST, web)
    print(
        f"Ассеты синхронизированы: растения — записано {pw}, удалено устаревших {pr}; "
        f"web — записано {ww}, удалено устаревших {wr}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
