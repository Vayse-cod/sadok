"""Общие зависимости роутеров."""
from __future__ import annotations

from datetime import datetime
from typing import Iterator

from fastapi import Request

from .. import db
from ..library import PlantLibrary


def get_conn(request: Request) -> Iterator:
    conn = db.connect(request.app.state.settings.db_path)
    try:
        yield conn
    finally:
        conn.close()


def get_now(request: Request) -> datetime:
    return request.app.state.clock.now()


def get_library(request: Request) -> PlantLibrary:
    return request.app.state.library
