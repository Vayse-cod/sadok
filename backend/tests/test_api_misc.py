"""Интеграционные тесты API: настройки, погода, сад, зоны, рекомендации, журнал."""
from __future__ import annotations

import json
from pathlib import Path

from app import weather as weather_mod
from app.weather import WeatherError, normalize_forecast
from tests.helpers import seed_weather

FIXTURES = Path(__file__).parent / "fixtures"
MOSCOW = {"name": "Москва", "lat": 55.7558, "lon": 37.6173, "timezone": "Europe/Moscow"}


def _set_location(client, loc=None):
    r = client.put("/api/v1/settings/location", json=loc or MOSCOW)
    assert r.status_code == 200, r.text
    return r.json()


def test_health(client):
    r = client.get("/api/v1/health")
    assert r.status_code == 200
    data = r.json()
    assert data["ok"] is True
    assert data["plants_in_library"] >= 50
    assert data["library_errors"] == []
    assert data["scheduler_enabled"] is False


def test_openapi_and_docs(client):
    r = client.get("/openapi.json")
    assert r.status_code == 200
    paths = r.json()["paths"]
    assert "/api/v1/library/plants" in paths
    assert "/api/device/telemetry" in paths
    assert "/api/v1/watering/manual" in paths


def test_settings_get_and_location_validation(client):
    r = client.get("/api/v1/settings")
    assert r.status_code == 200
    data = r.json()
    assert data["location"] is None
    assert data["watering"]["enabled"] is True
    assert data["password_set"] is False

    loc = _set_location(client)["location"]
    assert loc["name"] == "Москва"
    assert loc["timezone"] == "Europe/Moscow"
    assert client.get("/api/v1/settings").json()["location"]["lat"] == 55.7558

    assert client.put("/api/v1/settings/location", json={**MOSCOW, "lat": 100}).status_code == 422
    assert client.put("/api/v1/settings/location", json={**MOSCOW, "lon": -181}).status_code == 422
    assert client.put("/api/v1/settings/location", json={**MOSCOW, "timezone": "Mars/Olympus"}).status_code == 422
    assert client.put("/api/v1/settings/location", json={**MOSCOW, "name": ""}).status_code == 422


def test_geocode_validation_without_network(client):
    # слишком короткий запрос отклоняется до обращения к сети
    assert client.get("/api/v1/geocode", params={"q": "М"}).status_code == 422


def test_library_endpoints(client):
    groups = client.get("/api/v1/library/groups").json()["groups"]
    assert len(groups) == 12
    assert all(g["count"] > 0 for g in groups)
    assert {g["id"] for g in groups} == {
        "fruit_trees", "berry_plants", "southern_crops", "vines", "vegetables", "field_crops",
        "herbs", "ornamental_shrubs", "conifers", "perennials", "annuals", "houseplants",
    }

    all_plants = client.get("/api/v1/library/plants").json()
    assert all_plants["total"] == sum(g["count"] for g in groups)
    assert all_plants["total"] >= 50

    fruits = client.get("/api/v1/library/plants", params={"group": "fruit_trees"}).json()["plants"]
    assert {p["id"] for p in fruits} >= {"apple", "pear", "cherry", "plum", "apricot", "peach"}
    assert all(p["group"] == "fruit_trees" for p in fruits)

    found = client.get("/api/v1/library/plants", params={"q": "Malus"}).json()["plants"]
    assert [p["id"] for p in found] == ["apple"]
    found_ru = client.get("/api/v1/library/plants", params={"q": "томат"}).json()["plants"]
    assert "tomato" in [p["id"] for p in found_ru]
    assert client.get("/api/v1/library/plants", params={"q": "несуществующее растение"}).json()["total"] == 0

    detail = client.get("/api/v1/library/plants/apple").json()
    assert detail["name"] == "Яблоня"
    assert detail["group_name"] == "Плодовые деревья"
    assert detail["group_icon"]
    assert len(detail["diseases"]) >= 3 and len(detail["pests"]) >= 3
    assert detail["care"]["fertilizing"]
    assert client.get("/api/v1/library/plants/unknown_plant").status_code == 404


def test_weather_requires_location(client):
    r = client.get("/api/v1/weather")
    assert r.status_code == 400
    assert "местоположение" in r.json()["detail"].lower()


def test_weather_from_cache_and_stale_fallback(client, app, monkeypatch, summer_weather):
    _set_location(client)
    seed_weather(app, summer_weather, app.state.clock.now())

    r = client.get("/api/v1/weather")
    assert r.status_code == 200
    data = r.json()
    assert data["source"] == "cache" and data["stale"] is False
    assert data["current"]["emoji"]
    assert data["current"]["description"]
    assert len(data["hourly"]) > 48
    assert len(data["daily"]) == 7
    assert data["location"]["name"] == "Москва"
    assert data["daily"][0]["description"]
    assert data["timezone"] == "Europe/Moscow"

    # просроченный кеш + сеть недоступна → отдаём устаревший прогноз с предупреждением
    seed_weather(app, summer_weather, app.state.clock.now(), stale=True)

    def fail(location, timeout):
        raise WeatherError("нет связи с Open-Meteo")

    monkeypatch.setattr(weather_mod, "fetch_forecast", fail)
    r = client.get("/api/v1/weather")
    assert r.status_code == 200
    data = r.json()
    assert data["stale"] is True and data["source"] == "cache"
    assert "нет связи" in data["error"]
    # принудительное обновление при недоступной сети тоже отдаёт устаревший кеш
    r = client.post("/api/v1/weather/refresh")
    assert r.status_code == 200 and r.json()["stale"] is True


def test_weather_refresh_parses_real_openmeteo_fixture(client, app, monkeypatch):
    _set_location(client)
    raw = json.loads((FIXTURES / "weather_openmeteo_moscow.json").read_text(encoding="utf-8"))
    calls = []

    def fake_fetch(location, timeout):
        calls.append((location, timeout))
        return raw

    monkeypatch.setattr(weather_mod, "fetch_forecast", fake_fetch)
    r = client.post("/api/v1/weather/refresh")
    assert r.status_code == 200, r.text
    data = r.json()
    assert len(calls) == 1
    assert data["source"] == "network" and data["stale"] is False
    assert data["timezone"] == raw["timezone"]
    assert data["current"]["temperature"] == raw["current"]["temperature_2m"]
    assert data["current"]["wind_speed"] == raw["current"]["wind_speed_10m"]
    assert len(data["hourly"]) == len(raw["hourly"]["time"])
    assert data["hourly"][0]["precip_prob"] == raw["hourly"]["precipitation_probability"][0]
    assert data["daily"][0]["temp_min"] == raw["daily"]["temperature_2m_min"][0]
    # второй запрос берётся из кеша, сеть не дёргается
    r2 = client.get("/api/v1/weather")
    assert r2.status_code == 200 and r2.json()["source"] == "cache"
    assert len(calls) == 1


def test_weather_unavailable_returns_502(client, app, monkeypatch):
    _set_location(client)

    def fail(location, timeout):
        raise WeatherError("таймаут")

    monkeypatch.setattr(weather_mod, "fetch_forecast", fail)
    r = client.get("/api/v1/weather")
    assert r.status_code == 502
    assert "таймаут" in r.json()["detail"]


def test_normalize_forecast_handles_missing_fields():
    norm = normalize_forecast({"current": {}, "hourly": {"time": ["2026-06-15T06:00"]}, "daily": {}})
    assert norm["hourly"][0]["temperature_2m"] is None
    assert norm["hourly"][0]["precip"] == 0.0
    assert norm["hourly"][0]["et0"] == 0.0
    assert norm["daily"] == []
    assert norm["current"]["temperature"] is None


def test_zones_crud_and_validation(client):
    dev = client.post("/api/v1/devices", json={"name": "ESP32-1", "kind": "esp32"}).json()["device"]
    body = {
        "name": "Теплица", "device_id": dev["id"], "relay_channel": 1, "sensor_channel": 2,
        "moisture_min": 35, "moisture_target": 55, "pulse_sec": 60, "max_daily_sec": 300,
        "window1_start": "07:00", "window1_end": "10:00", "window2_start": "18:30", "window2_end": "20:30",
    }
    r = client.post("/api/v1/zones", json=body)
    assert r.status_code == 201, r.text
    zone = r.json()["zone"]
    assert zone["name"] == "Теплица" and zone["moisture_min"] == 35 and zone["relay_channel"] == 1

    # валидация
    assert client.post("/api/v1/zones", json={**body, "moisture_min": 60, "moisture_target": 50}).status_code == 422
    assert client.post("/api/v1/zones", json={**body, "window1_start": "25:00"}).status_code == 422
    assert client.post("/api/v1/zones", json={**body, "relay_channel": 0}).status_code == 422
    assert client.post("/api/v1/zones", json={**body, "device_id": 999}).status_code == 422
    assert client.post("/api/v1/zones", json={**body, "name": ""}).status_code == 422

    r = client.patch(f"/api/v1/zones/{zone['id']}", json={"name": "Теплица №1", "moisture_min": 40})
    assert r.status_code == 200
    assert r.json()["zone"]["name"] == "Теплица №1" and r.json()["zone"]["moisture_target"] == 55
    # после патча цель меньше минимума
    assert client.patch(f"/api/v1/zones/{zone['id']}", json={"moisture_target": 20}).status_code == 422
    # отвязка устройства
    r = client.patch(f"/api/v1/zones/{zone['id']}", json={"clear_device": True})
    assert r.status_code == 200 and r.json()["zone"]["device_id"] is None

    listed = client.get("/api/v1/zones").json()["zones"]
    assert len(listed) == 1 and listed[0]["plants_count"] == 0
    assert listed[0]["decision"]["reason_code"] == "no_device"
    assert client.delete(f"/api/v1/zones/{zone['id']}").status_code == 200
    assert client.get("/api/v1/zones").json()["zones"] == []
    assert client.delete(f"/api/v1/zones/{zone['id']}").status_code == 404


def test_garden_crud(client):
    zone = client.post("/api/v1/zones", json={"name": "Зона А"}).json()["zone"]
    r = client.post("/api/v1/garden", json={"plant_id": "apple", "zone_id": zone["id"], "nickname": "Антоновка",
                                            "planted_on": "2024-04-20", "quantity": 2, "notes": "У забора"})
    assert r.status_code == 201, r.text
    item = r.json()["item"]
    assert item["plant"]["name"] == "Яблоня"
    assert item["zone_name"] == "Зона А"
    assert item["nickname"] == "Антоновка" and item["quantity"] == 2

    assert client.post("/api/v1/garden", json={"plant_id": "nope"}).status_code == 422
    assert client.post("/api/v1/garden", json={"plant_id": "apple", "zone_id": 999}).status_code == 404
    assert client.post("/api/v1/garden", json={"plant_id": "apple", "planted_on": "20.04.2024"}).status_code == 422
    assert client.post("/api/v1/garden", json={"plant_id": "apple", "quantity": 0}).status_code == 422

    items = client.get("/api/v1/garden").json()["items"]
    assert len(items) == 1
    r = client.patch(f"/api/v1/garden/{item['id']}", json={"nickname": "Белый налив", "quantity": 1})
    assert r.status_code == 200
    assert r.json()["item"]["nickname"] == "Белый налив"
    r = client.patch(f"/api/v1/garden/{item['id']}", json={"clear_zone": True})
    assert r.status_code == 200 and r.json()["item"]["zone_id"] is None

    # удаление зоны не удаляет растение, а лишь отвязывает его
    client.patch(f"/api/v1/garden/{item['id']}", json={"zone_id": zone["id"]})
    client.delete(f"/api/v1/zones/{zone['id']}")
    items = client.get("/api/v1/garden").json()["items"]
    assert len(items) == 1 and items[0]["zone_id"] is None
    assert client.delete(f"/api/v1/garden/{item['id']}").status_code == 200
    assert client.get("/api/v1/garden").json()["items"] == []
    assert client.delete(f"/api/v1/garden/{item['id']}").status_code == 404


def test_advice_without_location_and_empty_garden(client):
    data = client.get("/api/v1/advice").json()
    rules = [c["rule"] for c in data["recommendations"]]
    assert "setup_location" in rules
    assert "garden_empty" in rules
    assert data["weather"] is None
    assert data["summary"]["total"] == len(data["recommendations"])
    for card in data["recommendations"]:
        assert card["id"] and card["title"] and card["detail"] and isinstance(card["actions"], list)
        assert 1 <= card["priority"] <= 4


def test_advice_full_flow_and_completion(client, app, summer_weather, library):
    _set_location(client)
    seed_weather(app, summer_weather, app.state.clock.now())
    zone = client.post("/api/v1/zones", json={"name": "Плодовый сад"}).json()["zone"]
    r = client.post("/api/v1/garden", json={"plant_id": "apple", "zone_id": zone["id"]})
    assert r.status_code == 201
    r = client.post("/api/v1/garden", json={"plant_id": "tomato", "zone_id": zone["id"]})
    assert r.status_code == 201

    data = client.get("/api/v1/advice").json()
    assert data["weather"] is not None and "hourly" not in data["weather"]
    assert data["weather"]["current"]["emoji"]
    recs = data["recommendations"]
    rules = [c["rule"] for c in recs]
    # жарко и сухо без датчика → dry_period; в июне есть подкормки; осмотр вредителей
    assert "dry_period" in rules
    assert "feeding" in rules
    assert "pest_monitor" in rules
    assert [c["priority"] for c in recs] == sorted(c["priority"] for c in recs)

    feeding = [c for c in recs if c["rule"] == "feeding"]
    assert any("apple" in c["plants"] for c in feeding)
    card = next(c for c in feeding if "apple" in c["plants"])
    assert card["done_kind"] == "feeding"

    # отмечаем подкормку яблони выполненной → карточка исчезает, в журнале появляется запись
    r = client.post("/api/v1/advice/complete", json={
        "category": card["category"], "title": card["title"], "plant_ids": card["plants"]})
    assert r.status_code == 201, r.text
    assert r.json()["created"] == len(card["plants"])
    data2 = client.get("/api/v1/advice").json()
    feeding2 = [c for c in data2["recommendations"] if c["rule"] == "feeding" and "apple" in c["plants"]]
    assert feeding2 == []

    log = client.get("/api/v1/care-log").json()["items"]
    assert log[0]["kind"] == "feeding" and log[0]["plant_id"] == "apple"
    assert log[0]["plant_name"] == "Яблоня"

    # удаление записи возвращает рекомендацию
    assert client.delete(f"/api/v1/care-log/{log[0]['id']}").status_code == 200
    data3 = client.get("/api/v1/advice").json()
    assert any(c["rule"] == "feeding" and "apple" in c["plants"] for c in data3["recommendations"])


def test_advice_complete_validation(client):
    assert client.post("/api/v1/advice/complete", json={
        "category": "weather", "title": "Погода", "plant_ids": ["apple"]}).status_code == 422
    assert client.post("/api/v1/advice/complete", json={
        "category": "feeding", "title": "Подкормка", "plant_ids": ["unknown"]}).status_code == 422


def test_care_log_manual_crud(client):
    assert client.post("/api/v1/care-log", json={"kind": "treatment", "title": "Опрыскивание", "plant_id": "nope"}).status_code == 422
    assert client.post("/api/v1/care-log", json={"kind": "treatment", "title": "Опрыскивание", "zone_id": 999}).status_code == 422
    assert client.post("/api/v1/care-log", json={"kind": "nope", "title": "x"}).status_code == 422
    r = client.post("/api/v1/care-log", json={
        "kind": "treatment", "title": "Профилактика парши", "plant_id": "apple",
        "product": "Фитоспорин-М", "note": "по инструкции"})
    assert r.status_code == 201, r.text
    entry = r.json()["entry"]
    assert entry["kind"] == "treatment" and entry["plant_id"] == "apple"
    items = client.get("/api/v1/care-log").json()["items"]
    assert items[0]["id"] == entry["id"] and items[0]["plant_name"] == "Яблоня"
    assert client.delete(f"/api/v1/care-log/{entry['id']}").status_code == 200
    assert client.delete(f"/api/v1/care-log/{entry['id']}").status_code == 404


def test_watering_config_update(client):
    r = client.put("/api/v1/watering/config", json={"min_interval_min": 30, "rain_mm_threshold": 3.5})
    assert r.status_code == 200, r.text
    cfg = r.json()["config"]
    assert cfg["min_interval_min"] == 30 and cfg["rain_mm_threshold"] == 3.5
    assert cfg["enabled"] is True and cfg["settle_min"] == 15  # остальные поля сохранились
    assert client.get("/api/v1/settings").json()["watering"]["min_interval_min"] == 30
    assert client.put("/api/v1/watering/config", json={"rain_prob_threshold": 150}).status_code == 422
    assert client.put("/api/v1/watering/config", json={"min_interval_min": -5}).status_code == 422
    r = client.put("/api/v1/watering/config", json={"enabled": False})
    assert r.json()["config"]["enabled"] is False
    assert client.get("/api/v1/watering/overview").json()["config"]["enabled"] is False


def test_devices_crud(client):
    r = client.post("/api/v1/devices", json={"name": "Симулятор", "kind": "simulator"})
    assert r.status_code == 201
    data = r.json()
    token = data["token"]
    assert token.startswith("sdk_")
    dev = data["device"]
    assert "token_hash" not in dev
    listed = client.get("/api/v1/devices").json()["devices"]
    assert len(listed) == 1 and listed[0]["online"] is False and listed[0]["zones"] == []
    assert "token_hash" not in listed[0]
    assert client.post("/api/v1/devices", json={"name": "", "kind": "esp32"}).status_code == 422
    assert client.post("/api/v1/devices", json={"name": "x", "kind": "toaster"}).status_code == 422
    assert client.delete(f"/api/v1/devices/{dev['id']}").status_code == 200
    assert client.delete(f"/api/v1/devices/{dev['id']}").status_code == 404
    assert client.get("/api/v1/devices").json()["devices"] == []


def test_events_log_after_device_creation(client):
    client.post("/api/v1/devices", json={"name": "ESP32", "kind": "esp32"})
    events = client.get("/api/v1/events").json()["events"]
    assert len(events) == 1 and "ESP32" in events[0]["message"]
