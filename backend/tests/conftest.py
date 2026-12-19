"""Общие фикстуры тестов."""
from __future__ import annotations

import sys
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

BACKEND_DIR = Path(__file__).resolve().parents[1]
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from app.config import Settings, PROJECT_ROOT  # noqa: E402
from app.main import create_app  # noqa: E402
from tests.helpers import SUMMER_NOW, make_weather  # noqa: E402

PLANTS_DIR = BACKEND_DIR / "app" / "data" / "plants"


@pytest.fixture(scope="session")
def library():
    """Библиотека растений, загруженная напрямую (без запуска приложения)."""
    from app.library import PlantLibrary

    return PlantLibrary.load(PLANTS_DIR)


@pytest.fixture
def settings(tmp_path) -> Settings:
    return Settings(
        db_path=tmp_path / "sadik-test.db",
        frontend_dir=PROJECT_ROOT / "frontend",
        plants_dir=PLANTS_DIR,
        fake_now=SUMMER_NOW.isoformat(),
        scheduler_enabled=False,
        weather_ttl_sec=86400,
        weather_http_timeout_sec=1.0,
    )


@pytest.fixture
def app(settings):
    return create_app(settings)


@pytest.fixture
def client(app):
    with TestClient(app) as c:
        yield c


@pytest.fixture
def summer_weather():
    """Погода на 15.06.2026 06:30 МСК: тепло, без дождя, ветер 2 м/с, вечером сухое окно."""
    return make_weather(SUMMER_NOW, tmin=15, tmax=26, wind=2.0)
