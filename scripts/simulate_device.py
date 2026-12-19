#!/usr/bin/env python3
"""Виртуальный контроллер «Садок» — проверка автополива без железа.

Имитирует ESP32 из firmware/esp32_sadik: отправляет влажность почвы, опрашивает команды,
включает/выключает «реле» и подтверждает выполнение. Влажность растёт, пока «реле» открыто,
и постепенно падает в остальное время.

Пример:
    python scripts/simulate_device.py --token sdk_... --channels 2 --start 24

Токен берётся в приложении: «Полив» → «Контроллеры» → «Добавить» (тип «Симулятор»).
Сервер по умолчанию: http://127.0.0.1:8000 (или переменная SADIK_SERVER).
"""
from __future__ import annotations

import argparse
import os
import sys
import time
from datetime import datetime, timezone

try:
    import httpx
except ImportError:  # pragma: no cover
    print("Не установлен httpx. Выполните: pip install -r requirements.txt")
    sys.exit(1)


def iso_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def parse_iso(value: str | None) -> datetime | None:
    if not value:
        return None
    try:
        dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
        return dt if dt.tzinfo else dt.replace(tzinfo=timezone.utc)
    except ValueError:
        return None


def log(message: str) -> None:
    print(f"[{datetime.now().strftime('%H:%M:%S')}] {message}", flush=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="Виртуальный контроллер автополива «Садок»")
    parser.add_argument("--server", default=os.environ.get("SADIK_SERVER", "http://127.0.0.1:8000"))
    parser.add_argument("--token", default=os.environ.get("SADIK_DEVICE_TOKEN", ""), help="токен устройства sdk_…")
    parser.add_argument("--channels", type=int, default=1, help="число каналов (1–8)")
    parser.add_argument("--start", type=float, default=32.0, help="стартовая влажность, %%")
    parser.add_argument("--dry-rate", type=float, default=0.35, help="скорость высыхания, %% в минуту")
    parser.add_argument("--wet-rate", type=float, default=4.0, help="скорость набора влаги при поливе, %% в минуту")
    parser.add_argument("--interval", type=float, default=5.0, help="интервал телеметрии, сек")
    parser.add_argument("--poll", type=float, default=2.0, help="интервал опроса команд, сек")
    parser.add_argument("--max-relays", type=int, default=1, help="сколько реле можно держать включёнными одновременно")
    args = parser.parse_args()

    if not args.token:
        print("Не указан токен. Запустите: python scripts/simulate_device.py --token sdk_...")
        return 2
    channels = max(1, min(8, args.channels))
    base = args.server.rstrip("/")
    headers = {"Authorization": f"Bearer {args.token}", "Content-Type": "application/json"}

    moisture = [max(3.0, min(95.0, args.start)) for _ in range(channels)]
    relay_on = [False] * channels
    job_end: list[float | None] = [None] * channels
    executed: dict[str, str] = {}  # id команды -> статус выполнения (антидубль)
    seq = 0
    started = time.monotonic()
    last = started
    next_telemetry = started
    next_poll = started
    fails: list[str] = []
    log(f"Виртуальный контроллер запущен: {base}, каналов {channels}, стартовая влажность {args.start:.0f}%")

    with httpx.Client(timeout=8.0) as client:
        try:
            while True:
                now = time.monotonic()
                dt_min = (now - last) / 60.0
                last = now
                for i in range(channels):
                    if relay_on[i]:
                        moisture[i] = min(96.0, moisture[i] + args.wet_rate * dt_min)
                        if job_end[i] is not None and now >= job_end[i]:
                            relay_on[i] = False
                            job_end[i] = None
                            log(f"канал {i + 1}: время вышло — «реле» выключено, влажность {moisture[i]:.1f}%")
                    else:
                        moisture[i] = max(3.0, moisture[i] - args.dry_rate * dt_min)
                    # «протечка» аналога АЦП: значение вне 0..100 не отправляем
                # --- телеметрия ---
                if now >= next_telemetry:
                    next_telemetry = now + args.interval
                    seq += 1
                    body = {
                        "fw": "sadik-simulator/1.0", "seq": seq,
                        "rssi": -52, "uptime_sec": int(now - started),
                        "readings": [{"ch": i + 1, "type": "soil_moisture", "value": round(moisture[i], 1)} for i in range(channels)],
                        "relays": {str(i + 1): ("on" if relay_on[i] else "off") for i in range(channels)},
                        "faults": fails,
                    }
                    fails = []
                    try:
                        r = client.post(base + "/api/device/telemetry", json=body, headers=headers)
                        if r.status_code == 200:
                            data = r.json()
                            if data.get("warnings"):
                                log(f"сервер предупреждает: {'; '.join(data['warnings'])}")
                            if data.get("tick_error"):
                                log(f"ошибка планировщика на сервере: {data['tick_error']}")
                        elif r.status_code == 401:
                            log("ОШИБКА 401: неверный токен устройства")
                        else:
                            log(f"телеметрия отклонена: HTTP {r.status_code} {r.text[:200]}")
                    except httpx.HTTPError as exc:
                        log(f"нет связи с сервером: {exc}")
                # --- команды ---
                if now >= next_poll:
                    next_poll = now + args.poll
                    try:
                        r = client.get(base + "/api/device/commands", headers=headers)
                        if r.status_code != 200:
                            continue
                        commands = r.json().get("commands") or []
                    except (httpx.HTTPError, ValueError):
                        continue
                    for cmd in commands:
                        cid = cmd.get("id", "")
                        ctype = cmd.get("type", "")
                        payload = cmd.get("payload") or {}
                        status, result, error = "failed", {}, ""
                        if cid in executed and ctype in ("water_on", "water_off", "stop_all"):
                            status, error = "done", "already executed"
                        elif ctype == "water_on":
                            ch = int(payload.get("channel") or 0)
                            dur = int(payload.get("duration_sec") or 0)
                            exp = parse_iso(cmd.get("expires_at"))
                            active = sum(1 for x in relay_on if x)
                            if ch < 1 or ch > channels or dur <= 0:
                                error = "bad channel or duration"
                            elif exp is None or datetime.now(timezone.utc) > exp:
                                error = "command expired"
                            elif relay_on[ch - 1] or active >= args.max_relays:
                                error = "busy: relay limit reached"
                            else:
                                relay_on[ch - 1] = True
                                job_end[ch - 1] = now + dur
                                status = "done"
                                result = {"started": True, "channel": ch, "duration_sec": dur}
                                log(f"команда {cid[:8]}: water_on канал {ch} на {dur} с — «реле» включено")
                        elif ctype == "water_off":
                            ch = int(payload.get("channel") or 0)
                            if ch < 1 or ch > channels:
                                error = "bad channel"
                            else:
                                relay_on[ch - 1] = False
                                job_end[ch - 1] = None
                                status = "done"
                                log(f"команда {cid[:8]}: water_off канал {ch} — «реле» выключено")
                        elif ctype == "stop_all":
                            for i in range(channels):
                                relay_on[i] = False
                                job_end[i] = None
                            status = "done"
                            log(f"команда {cid[:8]}: stop_all — все «реле» выключены")
                        else:
                            error = f"unsupported command: {ctype}"
                            log(f"команда {cid[:8]} типа {ctype} отклонена (химия через автополив отключена)")
                        if error and status == "failed":
                            result = {"error": error}
                        try:
                            client.post(base + f"/api/device/commands/{cid}/ack",
                                        json={"status": status, "result": result}, headers=headers)
                        except httpx.HTTPError as exc:
                            log(f"не удалось подтвердить команду: {exc}")
                        if status == "done":
                            executed[cid] = status
                time.sleep(0.2)
        except KeyboardInterrupt:
            log("Остановлено пользователем. Активные «реле» сброшены (как при перезагрузке контроллера).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
