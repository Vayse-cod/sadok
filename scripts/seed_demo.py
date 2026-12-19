#!/usr/bin/env python3
"""Наполняет БД «Садка» демонстрационными данными (сад, зоны, контроллер, датчики).

Использование (из корня проекта, интерпретатором .venv):
    python scripts/seed_demo.py --fresh                 # обычный демо-сад, реальное время
    python scripts/seed_demo.py --fresh --summer        # летний демо-режим для скриншотов

Для летнего режима сервер запускается с фиксированным временем:
    $env:SADIK_FAKE_NOW = "2026-06-15T03:30:00+00:00"   (PowerShell)
    $env:SADIK_SCHEDULER = "0"
    uvicorn app.main:app --port 8000
Скрипт печатает токен устройства — его можно передать в scripts/simulate_device.py (в обычном режиме).
"""
from __future__ import annotations

import argparse
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend"))

from app import auth, db, weather as weather_mod  # noqa: E402
from app.config import Settings  # noqa: E402
from app.db import iso, set_setting  # noqa: E402
from app.library import PlantLibrary  # noqa: E402
from tests.helpers import make_weather  # noqa: E402

SUMMER_NOW = datetime(2026, 6, 15, 3, 30, tzinfo=timezone.utc)  # 06:30 МСК

PLANTS = [
    # plant_id, зона (индекс), сорт/подпись, посадка, количество, заметка
    ("apple", 3, "Антоновка", "2021-04-25", 2, "У забора, две яблони"),
    ("pear", 3, "Чижовская", "2022-04-30", 1, ""),
    ("tomato", 0, "Черри и сливка", "2026-05-18", 8, "Индетерминантные, подвязаны"),
    ("cucumber", 0, "Зозуля", "2026-05-20", 6, ""),
    ("pepper", 0, "Калифорнийское чудо", "2026-05-22", 5, ""),
    ("strawberry", 1, "Альбион", "2025-08-15", 24, "Ремонтантная грядка"),
    ("blackcurrant", 1, "Дачница", "2022-09-10", 3, ""),
    ("raspberry", 1, "Гусар", "2023-04-15", 5, ""),
    ("rose", 2, "Чайно-гибридные", "2023-05-01", 4, "Укрывные"),
    ("hydrangea", 2, "Метельчатая Грандифлора", "2022-09-01", 2, ""),
    ("peony", 2, "Ито-гибриды", "2021-08-20", 3, ""),
    ("phlox", 2, "Метельчатые", "2023-05-10", 5, ""),
    ("lavender", 2, "Узколистная", "2024-05-05", 3, "Сухое солнечное место"),
    ("hosta", 2, "Голубая", "2023-08-12", 6, "Тенистая часть клумбы"),
    ("petunia", 2, "Ампельная", "2026-05-25", 10, "В кашпо"),
]

ZONES = [
    # имя, канал реле, канал датчика, мин, цель, пульс, суточный лимит, заметка, влажность для сида
    ("Теплица", 1, 1, 35.0, 60.0, 60, 360, "томаты, огурцы, перец", 22.0),
    ("Ягодник", 2, 2, 30.0, 45.0, 90, 540, "земляника, смородина, малина", 34.0),
    ("Клумба у дома", 3, 3, 28.0, 42.0, 90, 600, "розы, гортензии, многолетники", 25.0),
    ("Плодовый сад", 4, 4, 30.0, 45.0, 120, 720, "яблоня, груша", 41.0),
]


def main() -> int:
    parser = argparse.ArgumentParser(description="Демо-данные для «Садка»")
    parser.add_argument("--db", default=str(ROOT / "data" / "demo.db"), help="путь к файлу БД")
    parser.add_argument("--fresh", action="store_true", help="удалить существующую БД перед наполнением")
    parser.add_argument("--summer", action="store_true", help="летний демо-режим (фиксированное время и тёплая погода)")
    parser.add_argument("--token", default="", help="токен устройства (по умолчанию генерируется; удобно для демо/скриптов)")
    args = parser.parse_args()

    db_path = Path(args.db)
    if args.fresh and db_path.exists():
        for suffix in ("", "-journal", "-wal", "-shm"):
            p = Path(str(db_path) + suffix)
            if p.exists():
                p.unlink()
    db.init_db(db_path)
    settings = Settings(db_path=db_path)
    settings.plants_dir = ROOT / "backend" / "app" / "data" / "plants"
    library = PlantLibrary.load(settings.plants_dir)

    now = SUMMER_NOW if args.summer else datetime.now(timezone.utc)
    conn = db.connect(db_path)
    try:
        location = {"name": "Москва (демо-сад)", "lat": 55.7558, "lon": 37.6173, "timezone": "Europe/Moscow"}
        set_setting(conn, "location", location)

        # Контроллер и токен
        token = args.token or auth.generate_device_token()
        cur = conn.execute(
            "INSERT INTO devices(name, kind, token_hash, last_seen_at, firmware, state, created_at) VALUES(?,?,?,?,?,?,?)",
            ("ESP32 в беседке", "esp32", auth.device_token_hash(token), iso(now), "sadik-simulator/1.0",
             '{"relays": {"1": "off", "2": "off", "3": "off", "4": "off"}, "rssi": -54, "seq": 142, "uptime_sec": 98640, "faults": [], "updated_at": "%s"}' % iso(now),
             iso(now - timedelta(days=20))),
        )
        device_id = cur.lastrowid

        zone_ids = []
        for order, (name, relay_ch, sensor_ch, mmin, mtarget, pulse, daily, note, moisture) in enumerate(ZONES):
            cur = conn.execute(
                "INSERT INTO zones(name, device_id, relay_channel, sensor_channel, moisture_min, moisture_target, pulse_sec, "
                "max_daily_sec, window1_start, window1_end, window2_start, window2_end, auto_enabled, crop_note, sort_order, created_at) "
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (name, device_id, relay_ch, sensor_ch, mmin, mtarget, pulse, daily, "06:00", "09:00", "18:00", "21:00", 1, note, order, iso(now - timedelta(days=20))),
            )
            zone_ids.append(cur.lastrowid)
            # история влажности за последние 40 минут (каждые 5 минут)
            for k in range(8, 0, -1):
                ts = now - timedelta(minutes=k * 5)
                value = round(moisture + k * 0.3 + (order - 1.5) * 0.1, 1)
                conn.execute("INSERT INTO readings(device_id, ch, type, value, ts) VALUES(?,?,?,?,?)",
                             (device_id, sensor_ch, "soil_moisture", max(5.0, min(95.0, value)), iso(ts)))

        for plant_id, zone_idx, nickname, planted_on, qty, notes in PLANTS:
            assert library.get(plant_id) is not None, f"нет растения {plant_id}"
            conn.execute(
                "INSERT INTO garden_plants(plant_id, zone_id, nickname, planted_on, quantity, notes, created_at) VALUES(?,?,?,?,?,?,?)",
                (plant_id, zone_ids[zone_idx], nickname, planted_on, qty, notes, iso(now - timedelta(days=15))),
            )

        # Немного записей в журнале ухода (подавляют повторные рекомендации по этим культурам)
        log_entries = [
            ("feeding", "Подкормка томатов комплексным удобрением", "tomato", zone_ids[0], "Растворин", "по инструкции, 3 дня назад", 3),
            ("treatment", "Профилактическая обработка роз от чёрной пятнистости", "rose", zone_ids[2], "Фитоспорин-М", "2 дня назад, вечером", 2),
            ("pruning", "Обрезка сирени после цветения", "lilac", None, "", "", 12),
            ("watering", "Полив ягодника вручную", "strawberry", zone_ids[1], "", "10 л/м²", 5),
        ]
        for kind, title, plant_id, zone_id, product, note, days_ago in log_entries:
            conn.execute(
                "INSERT INTO care_log(kind, title, plant_id, zone_id, product, note, ts) VALUES(?,?,?,?,?,?,?)",
                (kind, title, plant_id, zone_id, product, note, iso(now - timedelta(days=days_ago))),
            )
        db.log_event(conn, now - timedelta(days=20), "system", "Демо-данные загружены (scripts/seed_demo.py)")

        if args.summer:
            payload = make_weather(now, tmin=16, tmax=28, humidity=62, wind=2.0)
            payload["hourly"] = [h for h in payload["hourly"] if True]
            weather_mod.write_cache(conn, weather_mod.cache_key(location), location, payload,
                                    now - timedelta(minutes=8), now + timedelta(hours=20))
        conn.commit()
    finally:
        conn.close()

    print(f"БД: {db_path}")
    print(f"Контроллер: ESP32 в беседке (id={device_id})")
    print(f"Токен устройства: {token}")
    print("Зоны:", ", ".join(z[0] for z in ZONES))
    print(f"Растений в саду: {len(PLANTS)}")
    if args.summer:
        print('Летний режим: запустите сервер с SADIK_FAKE_NOW="2026-06-15T03:30:00+00:00" и SADIK_SCHEDULER="0"')
    else:
        print(f"Запуск симулятора: python scripts/simulate_device.py --token {token} --channels 4 --start 22")
    return 0


if __name__ == "__main__":
    sys.exit(main())
