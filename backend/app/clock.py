"""Часы приложения: реальное время или фиксированное (для демо и тестов)."""
from __future__ import annotations

from datetime import datetime, timezone

from .db import parse_dt


class Clock:
    def __init__(self, fake_now: str | datetime | None = None):
        self.fake: datetime | None = None
        if fake_now:
            self.fake = parse_dt(fake_now)
            if self.fake is not None:
                self.fake = self.fake.astimezone(timezone.utc)

    def now(self) -> datetime:
        if self.fake is not None:
            return self.fake
        return datetime.now(timezone.utc)

    def advance(self, **kwargs) -> datetime:
        """Сдвинуть фиксированное время (для тестов/симуляций)."""
        if self.fake is None:
            return self.now()
        from datetime import timedelta

        self.fake = self.fake + timedelta(**kwargs)
        return self.fake
