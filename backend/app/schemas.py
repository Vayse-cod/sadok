"""Pydantic-схемы запросов API."""
from __future__ import annotations

import re
from typing import Any, Literal
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

HHMM_RE = re.compile(r"^([01]\d|2[0-3]):[0-5]\d$")


def _check_hhmm(value: str) -> str:
    if not isinstance(value, str) or not HHMM_RE.match(value):
        raise ValueError("Время должно быть в формате ЧЧ:ММ, например 06:00")
    return value


def _check_tz(value: str) -> str:
    try:
        ZoneInfo(value)
    except (ZoneInfoNotFoundError, ValueError) as exc:
        raise ValueError("Неизвестный часовой пояс") from exc
    return value


# ---------- настройки ----------

class LocationIn(BaseModel):
    name: str = Field(default="Мой сад", min_length=1, max_length=120)
    lat: float = Field(ge=-90, le=90)
    lon: float = Field(ge=-180, le=180)
    timezone: str = "Europe/Moscow"

    _tz = field_validator("timezone")(_check_tz)


class WateringConfigIn(BaseModel):
    enabled: bool | None = Field(default=None)
    min_interval_min: int | None = Field(default=None, ge=0, le=1440)
    settle_min: int | None = Field(default=None, ge=0, le=240)
    sensor_max_age_min: int | None = Field(default=None, ge=1, le=720)
    rain_lookahead_hours: int | None = Field(default=None, ge=1, le=48)
    rain_mm_threshold: float | None = Field(default=None, ge=0, le=100)
    rain_prob_threshold: int | None = Field(default=None, ge=0, le=100)
    command_ttl_sec: int | None = Field(default=None, ge=15, le=600)
    online_timeout_sec: int | None = Field(default=None, ge=30, le=3600)
    max_manual_sec: int | None = Field(default=None, ge=5, le=3600)
    device_max_sec: int | None = Field(default=None, ge=5, le=7200)
    keep_readings_days: int | None = Field(default=None, ge=1, le=365)


# ---------- зоны ----------

class ZoneIn(BaseModel):
    name: str = Field(min_length=1, max_length=80)
    device_id: int | None = None
    relay_channel: int = Field(default=1, ge=1, le=16)
    sensor_channel: int = Field(default=1, ge=1, le=16)
    moisture_min: float = Field(default=30, ge=5, le=80)
    moisture_target: float = Field(default=45, ge=10, le=95)
    pulse_sec: int = Field(default=90, ge=10, le=1800)
    max_daily_sec: int = Field(default=600, ge=30, le=14400)
    window1_start: str = "06:00"
    window1_end: str = "09:00"
    window2_start: str = "18:00"
    window2_end: str = "21:00"
    auto_enabled: bool = True
    crop_note: str = Field(default="", max_length=300)
    sort_order: int = 0

    _h1 = field_validator("window1_start", "window1_end", "window2_start", "window2_end")(_check_hhmm)

    @model_validator(mode="after")
    def check_target(self) -> "ZoneIn":
        if self.moisture_target < self.moisture_min:
            raise ValueError("Целевая влажность должна быть не меньше минимальной")
        return self


class ZonePatch(BaseModel):
    name: str | None = Field(default=None, min_length=1, max_length=80)
    device_id: int | None = None
    clear_device: bool = False
    relay_channel: int | None = Field(default=None, ge=1, le=16)
    sensor_channel: int | None = Field(default=None, ge=1, le=16)
    moisture_min: float | None = Field(default=None, ge=5, le=80)
    moisture_target: float | None = Field(default=None, ge=10, le=95)
    pulse_sec: int | None = Field(default=None, ge=10, le=1800)
    max_daily_sec: int | None = Field(default=None, ge=30, le=14400)
    window1_start: str | None = None
    window1_end: str | None = None
    window2_start: str | None = None
    window2_end: str | None = None
    auto_enabled: bool | None = None
    crop_note: str | None = Field(default=None, max_length=300)
    sort_order: int | None = None

    @field_validator("window1_start", "window1_end", "window2_start", "window2_end")
    @classmethod
    def _hhmm(cls, v: str | None) -> str | None:
        return None if v is None else _check_hhmm(v)


# ---------- растения сада ----------

class GardenPlantIn(BaseModel):
    plant_id: str = Field(min_length=1, max_length=64)
    zone_id: int | None = None
    nickname: str = Field(default="", max_length=80)
    planted_on: str | None = Field(default=None, max_length=10)
    quantity: int = Field(default=1, ge=1, le=9999)
    notes: str = Field(default="", max_length=500)

    @field_validator("planted_on")
    @classmethod
    def _date(cls, v: str | None) -> str | None:
        if v in (None, ""):
            return None
        from datetime import date

        try:
            date.fromisoformat(v)
        except ValueError as exc:
            raise ValueError("Дата должна быть в формате ГГГГ-ММ-ДД") from exc
        return v


class GardenPlantPatch(BaseModel):
    zone_id: int | None = None
    clear_zone: bool = False
    nickname: str | None = Field(default=None, max_length=80)
    planted_on: str | None = Field(default=None, max_length=10)
    quantity: int | None = Field(default=None, ge=1, le=9999)
    notes: str | None = Field(default=None, max_length=500)

    @field_validator("planted_on")
    @classmethod
    def _date(cls, v: str | None) -> str | None:
        if v in (None, ""):
            return None
        from datetime import date

        try:
            date.fromisoformat(v)
        except ValueError as exc:
            raise ValueError("Дата должна быть в формате ГГГГ-ММ-ДД") from exc
        return v


# ---------- журнал ухода ----------

CareKind = Literal["watering", "treatment", "feeding", "pruning", "planting", "cover", "harvest", "other"]


class CareLogIn(BaseModel):
    kind: CareKind = "other"
    title: str = Field(min_length=2, max_length=200)
    plant_id: str | None = Field(default=None, max_length=64)
    zone_id: int | None = None
    product: str = Field(default="", max_length=200)
    note: str = Field(default="", max_length=1000)
    ts: str | None = None


class AdviceCompleteIn(BaseModel):
    category: str = Field(min_length=2, max_length=40)
    title: str = Field(min_length=2, max_length=200)
    plant_ids: list[str] = Field(default_factory=list, max_length=100)
    zone_id: int | None = None
    product: str = Field(default="", max_length=200)


# ---------- устройства и телеметрия ----------

class DeviceIn(BaseModel):
    name: str = Field(min_length=1, max_length=80)
    kind: Literal["esp32", "simulator"] = "esp32"


class TelemetryReading(BaseModel):
    model_config = ConfigDict(extra="ignore")
    ch: int = Field(ge=1, le=32)
    type: str = Field(min_length=1, max_length=32)
    value: float


class TelemetryIn(BaseModel):
    model_config = ConfigDict(extra="ignore")
    fw: str = Field(default="", max_length=64)
    seq: int | None = None
    rssi: int | None = None
    uptime_sec: int | None = Field(default=None, ge=0)
    readings: list[TelemetryReading] = Field(default_factory=list, max_length=64)
    relays: dict[str, Literal["on", "off"]] = Field(default_factory=dict)
    faults: list[str] = Field(default_factory=list, max_length=20)
    ip: str | None = None


class AckIn(BaseModel):
    status: Literal["done", "failed"]
    result: dict[str, Any] = Field(default_factory=dict)


class ManualWaterIn(BaseModel):
    zone_id: int
    duration_sec: int = Field(ge=5, le=7200)


class ZoneStopIn(BaseModel):
    zone_id: int


# ---------- авторизация ----------

class AuthSetupIn(BaseModel):
    password: str = Field(min_length=8, max_length=200)


class PasswordChangeIn(BaseModel):
    current_password: str = Field(default="", max_length=200)
    new_password: str = Field(default="", max_length=200)


class LoginIn(BaseModel):
    password: str = Field(min_length=1, max_length=200)
