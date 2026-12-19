"""Настройки приложения (читаются из переменных окружения)."""
from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

VERSION = "1.0.0"

# backend/app/config.py -> backend/app -> backend -> <корень проекта>
PROJECT_ROOT = Path(__file__).resolve().parents[2]


def _bool_env(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None:
        return default
    return raw.strip().lower() not in ("0", "false", "no", "off", "")


@dataclass
class Settings:
    db_path: Path = PROJECT_ROOT / "data" / "sadik.db"
    frontend_dir: Path = PROJECT_ROOT / "frontend"
    plants_dir: Path = Path(__file__).resolve().parent / "data" / "plants"
    fake_now: str | None = None          # SADIK_FAKE_NOW — фиксированное время (демо/тесты)
    scheduler_enabled: bool = True       # фоновый планировщик автополива
    scheduler_interval_sec: float = 30.0
    weather_ttl_sec: int = 1800
    weather_http_timeout_sec: float = 6.0
    allow_registration_of_devices: bool = True

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            db_path=Path(os.environ.get("SADIK_DB_PATH", str(cls.db_path))),
            frontend_dir=Path(os.environ.get("SADIK_FRONTEND_DIR", str(cls.frontend_dir))),
            plants_dir=Path(os.environ.get("SADIK_PLANTS_DIR", str(cls.plants_dir))),
            fake_now=os.environ.get("SADIK_FAKE_NOW") or None,
            scheduler_enabled=_bool_env("SADIK_SCHEDULER", True),
            scheduler_interval_sec=float(os.environ.get("SADIK_SCHEDULER_INTERVAL", "30")),
            weather_ttl_sec=int(os.environ.get("SADIK_WEATHER_TTL", "1800")),
            weather_http_timeout_sec=float(os.environ.get("SADIK_WEATHER_TIMEOUT", "6")),
        )
