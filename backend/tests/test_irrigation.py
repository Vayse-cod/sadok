"""Тесты автополива: чистая логика решений и сквозные сценарии с контроллером через API."""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest

from app import db, irrigation
from app.db import iso
from tests.helpers import EVENING_NOW, SUMMER_NOW, make_weather, seed_weather

TZ = "Europe/Moscow"
CFG = dict(db.DEFAULT_WATERING_CONFIG)


def make_zone(**over):
    base = {
        "id": 1, "name": "Зона 1", "device_id": 1, "relay_channel": 1, "sensor_channel": 1,
        "moisture_min": 30.0, "moisture_target": 45.0, "pulse_sec": 90, "max_daily_sec": 600,
        "window1_start": "06:00", "window1_end": "09:00", "window2_start": "18:00", "window2_end": "21:00",
        "auto_enabled": 1, "crop_note": "", "sort_order": 0,
    }
    base.update(over)
    return base


def make_state(**over):
    base = {
        "device": {"id": 1, "name": "ESP32", "last_seen_age_sec": 5.0},
        "online": True, "moisture": 22.0, "moisture_age_min": 5.0,
        "moisture_ts": iso(SUMMER_NOW - timedelta(minutes=5)),
        "active_event": None, "pending_command": None, "last_event": None,
        "last_auto_events": [], "auto_used_today_sec": 0,
    }
    base.update(over)
    return base


def now_msk(hour, minute=0, day=15, month=6):
    return datetime(2026, month, day, hour, minute, tzinfo=timezone.utc) - timedelta(hours=3)


# ---------- чистая логика решений ----------

def test_decide_waters_when_dry_in_window(summer_weather):
    d = irrigation.decide_zone(make_zone(), make_state(), summer_weather, SUMMER_NOW, TZ, CFG)
    assert d["action"] == "water"
    assert d["reason_code"] == "low_moisture"
    assert d["duration_sec"] == 90


def test_decide_skips_when_moisture_ok(summer_weather):
    d = irrigation.decide_zone(make_zone(), make_state(moisture=35.0), summer_weather, SUMMER_NOW, TZ, CFG)
    assert d["action"] == "skip" and d["reason_code"] == "moisture_ok"
    d2 = irrigation.decide_zone(make_zone(), make_state(moisture=30.0), summer_weather, SUMMER_NOW, TZ, CFG)
    assert d2["action"] == "water"  # ровно на пороге — поливаем
    assert "не выше порога" in d2["reason"]


@pytest.mark.parametrize("zone_change,state_change,expected", [
    ({"auto_enabled": 0}, {}, "disabled"),
    ({}, {"device": None}, "no_device"),
    ({}, {"online": False, "device": {"last_seen_age_sec": 600.0}}, "offline"),
    ({}, {"active_event": {"id": 5}}, "watering"),
    ({}, {"pending_command": {"id": "c1"}}, "command_pending"),
    ({}, {"moisture": None, "moisture_age_min": None}, "no_sensor"),
    ({}, {"moisture_age_min": 46.0}, "sensor_stale"),
])
def test_decide_skips_by_state(summer_weather, zone_change, state_change, expected):
    d = irrigation.decide_zone(make_zone(**zone_change), make_state(**state_change), summer_weather, SUMMER_NOW, TZ, CFG)
    assert d["action"] == "skip"
    assert d["reason_code"] == expected


def test_decide_paused_global(summer_weather):
    cfg = {**CFG, "enabled": False}
    d = irrigation.decide_zone(make_zone(), make_state(), summer_weather, SUMMER_NOW, TZ, cfg)
    assert d["reason_code"] == "paused"


def test_decide_outside_window_and_next_window(summer_weather):
    noon = now_msk(12, 0)
    d = irrigation.decide_zone(make_zone(), make_state(), summer_weather, noon, TZ, CFG)
    assert d["reason_code"] == "outside_window"
    assert d["next_window"] == "сегодня 18:00–21:00"
    night = now_msk(23, 0)
    d2 = irrigation.decide_zone(make_zone(), make_state(), summer_weather, night, TZ, CFG)
    assert d2["reason_code"] == "outside_window"
    assert d2["next_window"] == "завтра 06:00–09:00"
    # второе окно вечером
    evening = now_msk(19, 0)
    d3 = irrigation.decide_zone(make_zone(), make_state(), summer_weather, evening, TZ, CFG)
    assert d3["action"] == "water"


def test_decide_rain_expected_blocks():
    weather = make_weather(SUMMER_NOW, hour_overrides={k: {"precip": 1.2, "precip_prob": 80.0} for k in range(6, 12)})
    d = irrigation.decide_zone(make_zone(), make_state(), weather, SUMMER_NOW, TZ, CFG)
    assert d["reason_code"] == "rain_expected"
    assert "мм" in d["reason"]


def test_decide_daily_limit_and_duration_clamping(summer_weather):
    d = irrigation.decide_zone(make_zone(max_daily_sec=600, pulse_sec=90), make_state(auto_used_today_sec=560),
                               summer_weather, SUMMER_NOW, TZ, CFG)
    assert d["action"] == "water" and d["duration_sec"] == 40
    d2 = irrigation.decide_zone(make_zone(), make_state(auto_used_today_sec=595), summer_weather, SUMMER_NOW, TZ, CFG)
    assert d2["reason_code"] == "daily_limit"
    d3 = irrigation.decide_zone(make_zone(pulse_sec=120), make_state(), summer_weather, SUMMER_NOW, TZ,
                                 {**CFG, "device_max_sec": 45})
    assert d3["action"] == "water" and d3["duration_sec"] == 45


def test_decide_cooldown_and_settling(summer_weather):
    stopped_recent = SUMMER_NOW - timedelta(minutes=30)
    last = {"id": 1, "stopped_at": iso(stopped_recent), "effect_finalized": 1, "effect_low": 0}
    state = make_state(last_event=last, moisture_ts=iso(stopped_recent + timedelta(minutes=20)))
    d = irrigation.decide_zone(make_zone(), state, summer_weather, SUMMER_NOW, TZ, CFG)
    assert d["reason_code"] == "cooldown"
    assert "07:00" in d["reason"]

    # интервал прошёл (61 мин), но замер влажности сделан до stopped+settle_min(15 мин)
    stopped_old = SUMMER_NOW - timedelta(minutes=61)
    last_old = {"id": 2, "stopped_at": iso(stopped_old), "effect_finalized": 1, "effect_low": 0}
    stale_settle = make_state(last_event=last_old, moisture_ts=iso(stopped_old + timedelta(minutes=10)))
    d2 = irrigation.decide_zone(make_zone(), stale_settle, summer_weather, SUMMER_NOW, TZ, CFG)
    assert d2["reason_code"] == "settling"

    fresh = make_state(last_event=last_old, moisture_ts=iso(stopped_old + timedelta(minutes=16)),
                       moisture_age_min=45.0)
    d3 = irrigation.decide_zone(make_zone(), fresh, summer_weather, SUMMER_NOW, TZ, CFG)
    assert d3["action"] == "water"


def test_decide_no_effect_guard(summer_weather):
    e1 = {"effect_finalized": 1, "effect_low": 1}
    e2 = {"effect_finalized": 1, "effect_low": 1}
    d = irrigation.decide_zone(make_zone(), make_state(last_auto_events=[e1, e2]), summer_weather, SUMMER_NOW, TZ, CFG)
    assert d["reason_code"] == "no_effect"
    d2 = irrigation.decide_zone(make_zone(), make_state(last_auto_events=[{**e1, "effect_low": 0}, e2]),
                                summer_weather, SUMMER_NOW, TZ, CFG)
    assert d2["action"] == "water"
    # эффект ещё не подтверждён замером (effect_finalized=0) — не блокируем
    d3 = irrigation.decide_zone(make_zone(), make_state(last_auto_events=[{**e1, "effect_finalized": 0}, e2]),
                                summer_weather, SUMMER_NOW, TZ, CFG)
    assert d3["action"] == "water"


def test_unsupported_command_is_rejected(tmp_path):
    conn = db.connect(tmp_path / "x.db")
    db.init_db(tmp_path / "x.db")
    try:
        with pytest.raises(ValueError):
            irrigation.create_command(conn, device_id=1, type_="dose", payload={}, now=SUMMER_NOW)
    finally:
        conn.close()


# ---------- сквозные сценарии через API ----------

def _h(token: str) -> dict:
    return {"Authorization": f"Bearer {token}"}


def _telemetry(client, token, moisture, *, relay="off", ch=1, extra_readings=None, relays=None, seq=1):
    readings = [{"ch": ch, "type": "soil_moisture", "value": moisture}]
    if extra_readings:
        readings.extend(extra_readings)
    body = {
        "fw": "test-1.0", "seq": seq, "rssi": -58, "uptime_sec": 100, "readings": readings,
        "relays": relays if relays is not None else {str(ch): relay},
    }
    return client.post("/api/device/telemetry", json=body, headers=_h(token))


def _commands(client, token):
    r = client.get("/api/device/commands", headers=_h(token))
    assert r.status_code == 200, r.text
    return r.json()["commands"]


def _ack(client, token, command_id, status="done", result=None):
    r = client.post(f"/api/device/commands/{command_id}/ack",
                    json={"status": status, "result": result or {}}, headers=_h(token))
    assert r.status_code == 200, r.text
    return r.json()["command"]


@pytest.fixture
def env(client, app, summer_weather):
    r = client.put("/api/v1/settings/location", json={
        "name": "Москва", "lat": 55.7558, "lon": 37.6173, "timezone": "Europe/Moscow"})
    assert r.status_code == 200, r.text
    r = client.post("/api/v1/devices", json={"name": "Тестовый ESP32", "kind": "esp32"})
    assert r.status_code == 201, r.text
    device = r.json()["device"]
    token = r.json()["token"]
    r = client.post("/api/v1/zones", json={
        "name": "Грядка", "device_id": device["id"], "relay_channel": 1, "sensor_channel": 1,
        "moisture_min": 30, "moisture_target": 45, "pulse_sec": 90, "max_daily_sec": 600,
        "window1_start": "06:00", "window1_end": "09:00", "window2_start": "18:00", "window2_end": "21:00"})
    assert r.status_code == 201, r.text
    zone = r.json()["zone"]
    seed_weather(app, summer_weather, app.state.clock.now())
    return SimpleNamespace(device=device, token=token, zone=zone, zone_id=zone["id"])


def _overview(client):
    r = client.get("/api/v1/watering/overview")
    assert r.status_code == 200, r.text
    return r.json()


def test_auto_watering_end_to_end(client, app, env):
    # 1. Сухая почва → телеметрия сама запускает такт планировщика и создаёт команду
    r = _telemetry(client, env.token, 22.0, relay="off")
    assert r.status_code == 200, r.text
    assert r.json()["commands_ready"] == 1

    cmds = _commands(client, env.token)
    assert len(cmds) == 1
    cmd = cmds[0]
    assert cmd["type"] == "water_on"
    assert cmd["payload"]["channel"] == 1
    assert cmd["payload"]["duration_sec"] == 90
    assert cmd["payload"]["zone_id"] == env.zone_id
    assert cmd["expires_at"] is not None

    # повторный опрос не выдаёт water_on второй раз
    assert _commands(client, env.token) == []

    ov = _overview(client)
    z = ov["zones"][0]
    assert z["decision"]["reason_code"] == "command_pending"
    assert z["pending_command"]["id"] == cmd["id"]

    # 2. Контроллер включил клапан и подтвердил команду → открыто событие полива
    acked = _ack(client, env.token, cmd["id"], "done", {"started": True, "duration_sec": 90})
    assert acked["status"] == "done"
    ov = _overview(client)
    z = ov["zones"][0]
    assert z["active_event"] is not None
    assert z["active_event"]["planned_sec"] == 90
    assert z["active_event"]["moisture_before"] == 22.0
    assert z["decision"]["reason_code"] == "watering"

    # 3. Реле работает; телеметрия с relay=on не закрывает событие
    app.state.clock.advance(seconds=10)
    _telemetry(client, env.token, 23.0, relay="on", seq=2)
    assert _overview(client)["zones"][0]["active_event"] is not None

    # 4. По таймеру контроллер выключил реле и прислал влажность после полива
    app.state.clock.advance(seconds=81)  # всего 91 с > 90 с
    _telemetry(client, env.token, 31.0, relay="off", seq=3)
    ov = _overview(client)
    z = ov["zones"][0]
    assert z["active_event"] is None
    last = z["last_event"]
    assert last["status"] == "done"
    assert last["actual_sec"] == 90
    assert last["moisture_after"] == 31.0
    assert last["source"] == "auto"
    assert z["auto_used_today_sec"] == 90
    # после полива влажность 31% > порога 30% — новый полив не нужен
    assert z["decision"]["reason_code"] == "moisture_ok"
    assert z["decision"]["action"] == "skip"
    assert _commands(client, env.token) == []


def test_cooldown_settle_and_effect_tracking(client, app, env):
    _telemetry(client, env.token, 22.0)
    cmd = _commands(client, env.token)[0]
    _ack(client, env.token, cmd["id"], "done", {"started": True})
    app.state.clock.advance(seconds=5)
    _telemetry(client, env.token, 23.0, relay="on", seq=2)
    app.state.clock.advance(seconds=86)  # 91 с от старта
    _telemetry(client, env.token, 32.0, relay="off", seq=3)
    assert _overview(client)["zones"][0]["last_event"]["status"] == "done"

    # Через 20 минут влажность всё ещё низкая, но идёт пауза после полива
    app.state.clock.advance(minutes=20)
    _telemetry(client, env.token, 24.0, relay="off", seq=4)
    ov = _overview(client)
    assert ov["zones"][0]["decision"]["reason_code"] == "cooldown"
    assert ov["zones"][0]["pending_command"] is None
    assert _commands(client, env.token) == []

    # Ещё через 41 минуту (61 мин после остановки) и свежий замер — эффект полива +2 п.п. зафиксирован, полив снова нужен
    app.state.clock.advance(minutes=41)
    _telemetry(client, env.token, 24.0, relay="off", seq=5)
    ov = _overview(client)
    z = ov["zones"][0]
    assert z["last_event"]["effect_pp"] == 2.0
    assert z["last_event"]["effect_low"] == 0
    # планировщик принял решение о новом поливе и создал команду
    assert z["decision"]["reason_code"] == "command_pending"
    assert z["pending_command"] is not None
    cmds = _commands(client, env.token)
    assert len(cmds) == 1 and cmds[0]["type"] == "water_on"
    tick = ov["last_tick"]
    assert tick["decisions"][0]["action"] == "water"
    assert tick["decisions"][0]["reason_code"] == "low_moisture"


def test_rain_forecast_blocks_auto_watering(client, app, env):
    rainy = make_weather(SUMMER_NOW, hour_overrides={k: {"precip": 1.5, "precip_prob": 85.0} for k in range(6, 12)})
    seed_weather(app, rainy, app.state.clock.now())
    r = _telemetry(client, env.token, 20.0)
    assert r.status_code == 200
    assert r.json()["commands_ready"] == 0
    assert _commands(client, env.token) == []
    z = _overview(client)["zones"][0]
    assert z["decision"]["reason_code"] == "rain_expected"
    assert "дождь" in z["decision"]["reason"].lower()

    # Дождь прошёл, прогноз обновился — теперь полив разрешён
    seed_weather(app, make_weather(SUMMER_NOW, tmin=15, tmax=26), app.state.clock.now())
    app.state.clock.advance(seconds=30)
    r = _telemetry(client, env.token, 20.0, seq=2)
    assert r.json()["commands_ready"] == 1


def test_manual_watering_stop_and_redelivery(client, app, env):
    _telemetry(client, env.token, 55.0)  # влажность выше порога — автополив не мешает
    assert _commands(client, env.token) == []

    r = client.post("/api/v1/watering/manual", json={"zone_id": env.zone_id, "duration_sec": 120})
    assert r.status_code == 200, r.text
    cmd = r.json()["command"]
    assert cmd["type"] == "water_on" and cmd["source"] == "manual"

    # повторная заявка, пока команда не подтверждена
    r2 = client.post("/api/v1/watering/manual", json={"zone_id": env.zone_id, "duration_sec": 60})
    assert r2.status_code == 409

    cmds = _commands(client, env.token)
    assert len(cmds) == 1 and cmds[0]["type"] == "water_on"
    assert cmds[0]["payload"]["duration_sec"] == 120
    _ack(client, env.token, cmds[0]["id"], "done", {"started": True})

    ov = _overview(client)
    assert ov["zones"][0]["active_event"]["source"] == "manual"

    # пока идёт полив, ручной запуск запрещён
    r3 = client.post("/api/v1/watering/manual", json={"zone_id": env.zone_id, "duration_sec": 60})
    assert r3.status_code == 409

    # остановка: команда water_off доставляется повторно, пока не подтверждена
    r4 = client.post("/api/v1/watering/stop", json={"zone_id": env.zone_id})
    assert r4.status_code == 200
    stop_cmd = r4.json()["command"]
    assert stop_cmd["type"] == "water_off"
    first = _commands(client, env.token)
    second = _commands(client, env.token)
    assert [c["id"] for c in first] == [stop_cmd["id"]]
    assert [c["id"] for c in second] == [stop_cmd["id"]]  # повторная доставка
    _ack(client, env.token, stop_cmd["id"], "done")
    assert _commands(client, env.token) == []
    ov = _overview(client)
    z = ov["zones"][0]
    assert z["active_event"] is None
    assert z["last_event"]["status"] == "stopped"

    # офлайн-контроллер: ручной полив и остановка недоступны
    app.state.clock.advance(minutes=5)
    r5 = client.post("/api/v1/watering/manual", json={"zone_id": env.zone_id, "duration_sec": 30})
    assert r5.status_code == 409
    assert "не на связи" in r5.json()["detail"]
    r6 = client.post("/api/v1/watering/stop", json={"zone_id": env.zone_id})
    assert r6.status_code == 409

    # ошибки валидации
    assert client.post("/api/v1/watering/manual", json={"zone_id": env.zone_id, "duration_sec": 3}).status_code == 422
    assert client.post("/api/v1/watering/manual", json={"zone_id": 999, "duration_sec": 30}).status_code == 404


def test_manual_request_cancelled_by_stop(client, app, env):
    _telemetry(client, env.token, 55.0)
    r = client.post("/api/v1/watering/manual", json={"zone_id": env.zone_id, "duration_sec": 120})
    cmd = r.json()["command"]
    # пользователь передумал до того, как контроллер забрал команду
    r2 = client.post("/api/v1/watering/stop", json={"zone_id": env.zone_id})
    assert r2.status_code == 200
    cmds = _commands(client, env.token)
    assert [c["type"] for c in cmds] == ["water_off"]
    acked = _ack(client, env.token, cmds[0]["id"], "done")
    assert acked["status"] == "done"
    # событие не открылось, отменённая команда не выполнена
    ov = _overview(client)
    assert ov["zones"][0]["active_event"] is None
    assert ov["events"] == []
    log = client.get("/api/v1/watering/commands").json()["commands"]
    assert any(c["id"] == cmd["id"] and c["status"] == "cancelled" for c in log)


def test_stuck_relay_gets_forced_stop(client, app, env):
    _telemetry(client, env.token, 22.0)
    cmd = _commands(client, env.token)[0]
    _ack(client, env.token, cmd["id"], "done", {"started": True})
    app.state.clock.advance(seconds=5)
    _telemetry(client, env.token, 23.0, relay="on", seq=2)

    app.state.clock.advance(seconds=110)  # > 90 с + 15 с грации
    r = _telemetry(client, env.token, 25.0, relay="on", seq=3)
    assert r.status_code == 200
    assert r.json()["commands_ready"] >= 1
    cmds = _commands(client, env.token)
    assert len(cmds) == 1 and cmds[0]["type"] == "water_off"
    assert cmds[0]["payload"]["channel"] == 1

    ov = _overview(client)
    z = ov["zones"][0]
    assert z["active_event"] is None
    assert z["last_event"]["status"] == "stopped"
    events = client.get("/api/v1/events").json()["events"]
    assert any("осталось включённым" in e["message"] for e in events)

    _ack(client, env.token, cmds[0]["id"], "done")
    assert _overview(client)["zones"][0]["last_event"]["status"] == "stopped"


def test_water_on_expires_and_late_ack_ignored(client, app, env):
    _telemetry(client, env.token, 22.0)
    assert len(_commands(client, env.token)) == 1

    # вторая сухая телеметрия в окне: есть pending-команда → новую не создаём
    r = client.post("/api/device/telemetry", json={
        "fw": "t", "seq": 2, "readings": [{"ch": 1, "type": "soil_moisture", "value": 20.0}], "relays": {"1": "off"}},
        headers=_h(env.token))
    assert r.status_code == 200
    # команда уже была забрана (status=sent), новая не нужна
    assert _overview(client)["zones"][0]["pending_command"] is not None

    app.state.clock.advance(seconds=130)
    # срок команды истёк → устройство её не получит
    assert _commands(client, env.token) == []
    log = client.get("/api/v1/watering/commands").json()["commands"]
    water_on = [c for c in log if c["type"] == "water_on"][0]
    assert water_on["status"] == "expired"

    late = _ack(client, env.token, water_on["id"], "done", {"started": True})
    assert late["status"] == "expired"
    ov = _overview(client)
    assert ov["events"] == []  # просроченная команда не открыла полив


def test_device_auth_and_telemetry_validation(client, app, env):
    good = {"fw": "t", "seq": 1, "readings": [{"ch": 1, "type": "soil_moisture", "value": 55.0}], "relays": {"1": "off"}}
    assert client.post("/api/device/telemetry", json=good).status_code == 401
    assert client.post("/api/device/telemetry", json=good, headers=_h("sdk_wrong")).status_code == 401
    assert client.get("/api/device/commands", headers=_h("sdk_wrong")).status_code == 401

    # неизвестный тип и значение вне диапазона отбрасываются, в ответе — предупреждения
    bad = {"fw": "t", "seq": 2, "faults": ["датчик 2 оборван"], "readings": [
        {"ch": 1, "type": "soil_moisture", "value": 150.0},
        {"ch": 1, "type": "universe", "value": 1.0},
        {"ch": 1, "type": "soil_moisture", "value": 55.0},
    ], "relays": {"1": "off"}}
    r = client.post("/api/device/telemetry", json=bad, headers=_h(env.token))
    assert r.status_code == 200
    warnings = r.json()["warnings"]
    assert len(warnings) == 3
    assert any("вне диапазона" in w for w in warnings)
    z = _overview(client)["zones"][0]
    assert z["moisture"] == 55.0
    events = client.get("/api/v1/events").json()["events"]
    assert any("оборван" in e["message"] for e in events)

    # повторное предупреждение не спамит журнал
    client.post("/api/device/telemetry", json=bad, headers=_h(env.token))
    events2 = client.get("/api/v1/events").json()["events"]
    assert len([e for e in events2 if "оборван" in e["message"]]) == 1

    # чужое устройство не может подтвердить команду
    r = client.post("/api/v1/devices", json={"name": "Второй", "kind": "simulator"})
    other = r.json()
    client.post("/api/device/telemetry", json={
        "fw": "t", "seq": 3, "readings": [{"ch": 1, "type": "soil_moisture", "value": 20.0}], "relays": {"1": "off"}},
        headers=_h(env.token))
    cmd = _commands(client, env.token)[0]
    r = client.post(f"/api/device/commands/{cmd['id']}/ack", json={"status": "done", "result": {}},
                    headers=_h(other["token"]))
    assert r.status_code == 404

    # ротация токена: старый перестаёт работать, новый работает
    r = client.post(f"/api/v1/devices/{env.device['id']}/token")
    assert r.status_code == 200
    new_token = r.json()["token"]
    assert client.get("/api/device/commands", headers=_h(env.token)).status_code == 401
    assert client.get("/api/device/commands", headers=_h(new_token)).status_code == 200
    # удаление устройства
    assert client.delete(f"/api/v1/devices/{env.device['id']}").status_code == 200
    assert client.get("/api/device/commands", headers=_h(new_token)).status_code == 401
    # зона осталась, но без устройства
    zones = client.get("/api/v1/zones").json()["zones"]
    assert zones[0]["device_id"] is None


def test_zone_without_sensor_channel_mapping(client, app, env):
    # датчик влажности подключён ко второму каналу (ch=2), реле — к каналу 1
    r = client.patch(f"/api/v1/zones/{env.zone_id}", json={"sensor_channel": 2, "relay_channel": 1})
    assert r.status_code == 200, r.text
    r = _telemetry(client, env.token, 22.0, ch=2, relays={"1": "off", "2": "off"})
    assert r.status_code == 200
    assert r.json()["commands_ready"] == 1
    cmd = _commands(client, env.token)[0]
    assert cmd["payload"]["channel"] == 1  # клапан на реле 1
    z = _overview(client)["zones"][0]
    assert z["moisture"] == 22.0


def test_stop_all_command(client, app, env):
    _telemetry(client, env.token, 22.0)
    cmd = _commands(client, env.token)[0]
    _ack(client, env.token, cmd["id"], "done", {"started": True})
    app.state.clock.advance(seconds=5)
    _telemetry(client, env.token, 23.0, relay="on", seq=2)
    r = client.post("/api/v1/watering/stop-all")
    assert r.status_code == 200
    assert [c["type"] for c in r.json()["commands"]] == ["stop_all"]
    cmds = _commands(client, env.token)
    assert [c["type"] for c in cmds] == ["stop_all"]
    _ack(client, env.token, cmds[0]["id"], "done")
    ov = _overview(client)
    assert ov["zones"][0]["active_event"] is None
    assert ov["zones"][0]["last_event"]["status"] == "stopped"


def test_scheduler_tick_without_location_does_not_fail(app, client):
    summary = irrigation.run_scheduler_tick(app)
    assert summary["weather_source"] == "none"
    assert summary["decisions"] == []


def test_overview_requires_zone_online_for_auto(client, app, env):
    # без телеметрии контроллер офлайн
    z = _overview(client)["zones"][0]
    assert z["device_online"] is False
    assert z["decision"]["reason_code"] == "offline"
