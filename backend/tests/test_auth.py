"""Тесты пароля владельца, сессий, CSRF и rate-limit входа."""
from __future__ import annotations

import secrets

from fastapi.testclient import TestClient

ZONE = {"name": "Зона", "relay_channel": 1, "sensor_channel": 1}
# Тестовые пароли генерируются случайно при каждом запуске (это не секреты).
PASSWORD = secrets.token_urlsafe(12)
NEW_PASSWORD = secrets.token_urlsafe(12)
OTHER_PASSWORD = secrets.token_urlsafe(12)
WRONG_PASSWORD = "wrong-" + secrets.token_hex(4)
BAD_PASSWORD = "bad-" + secrets.token_hex(4)


def _setup(client, password=PASSWORD):
    r = client.post("/api/auth/setup", json={"password": password})
    assert r.status_code == 200, r.text
    return r.json()["csrf"]


def test_setup_csrf_logout_login_flow(client):
    st = client.get("/api/auth/status").json()
    assert st == {"password_set": False, "authenticated": True, "csrf": None}
    # без пароля API открыт
    assert client.get("/api/v1/settings").status_code == 200

    short = client.post("/api/auth/setup", json={"password": "short"})
    assert short.status_code == 422

    csrf = _setup(client)
    assert csrf
    st = client.get("/api/auth/status").json()
    assert st["password_set"] is True and st["authenticated"] is True and st["csrf"] == csrf
    assert client.post("/api/auth/setup", json={"password": OTHER_PASSWORD}).status_code == 409

    # чтение доступно с сессией
    assert client.get("/api/v1/settings").status_code == 200
    # мутации без CSRF запрещены
    assert client.post("/api/v1/zones", json=ZONE).status_code == 403
    r = client.post("/api/v1/zones", json=ZONE, headers={"X-CSRF-Token": "wrong"})
    assert r.status_code == 403
    r = client.post("/api/v1/zones", json=ZONE, headers={"X-CSRF-Token": csrf})
    assert r.status_code == 201
    zone_id = r.json()["zone"]["id"]
    assert client.patch(f"/api/v1/zones/{zone_id}", json={"name": "Новое"}).status_code == 403
    assert client.delete(f"/api/v1/zones/{zone_id}").status_code == 403
    assert client.delete(f"/api/v1/zones/{zone_id}", headers={"X-CSRF-Token": csrf}).status_code == 200

    # выход
    assert client.post("/api/auth/logout").status_code == 200
    assert client.get("/api/v1/settings").status_code == 401
    st = client.get("/api/auth/status").json()
    assert st["password_set"] is True and st["authenticated"] is False and st["csrf"] is None

    # неверный пароль, затем верный
    assert client.post("/api/auth/login", json={"password": WRONG_PASSWORD}).status_code == 401
    r = client.post("/api/auth/login", json={"password": PASSWORD})
    assert r.status_code == 200
    csrf2 = r.json()["csrf"]
    assert csrf2 and client.get("/api/v1/settings").status_code == 200
    assert client.post("/api/v1/zones", json=ZONE, headers={"X-CSRF-Token": csrf2}).status_code == 201


def test_login_rate_limit(app):
    with TestClient(app) as c:
        _setup(c)
        c.post("/api/auth/logout")
        for _ in range(5):
            assert c.post("/api/auth/login", json={"password": BAD_PASSWORD}).status_code == 401
        # шестая попытка блокируется, даже если пароль верный
        r = c.post("/api/auth/login", json={"password": PASSWORD})
        assert r.status_code == 429
        assert "попыток" in r.json()["detail"]


def test_change_and_remove_password(client):
    csrf = _setup(client)
    old_cookie = client.cookies.get("sadik_session")
    assert old_cookie

    # без CSRF смена пароля запрещена
    r = client.post("/api/auth/password", json={"current_password": PASSWORD, "new_password": NEW_PASSWORD})
    assert r.status_code == 403
    h = {"X-CSRF-Token": csrf}
    r = client.post("/api/auth/password", json={"current_password": "wrong", "new_password": NEW_PASSWORD}, headers=h)
    assert r.status_code == 403
    r = client.post("/api/auth/password", json={"current_password": PASSWORD, "new_password": "short"}, headers=h)
    assert r.status_code == 422

    r = client.post("/api/auth/password", json={"current_password": PASSWORD, "new_password": NEW_PASSWORD}, headers=h)
    assert r.status_code == 200, r.text
    new_csrf = r.json()["csrf"]
    assert new_csrf != csrf and r.json()["password_set"] is True

    # старая сессия инвалидирована (проверяем отдельным клиентом со старой cookie)
    c2 = TestClient(client.app)
    c2.cookies.set("sadik_session", old_cookie)
    assert c2.get("/api/v1/settings").status_code == 401

    # вход по старому паролю не работает, по новому — работает
    client.post("/api/auth/logout")
    assert client.post("/api/auth/login", json={"password": PASSWORD}).status_code == 401
    r = client.post("/api/auth/login", json={"password": NEW_PASSWORD})
    assert r.status_code == 200
    csrf3 = r.json()["csrf"]

    # снятие пароля пустым new_password
    r = client.post("/api/auth/password", json={"current_password": NEW_PASSWORD, "new_password": ""},
                    headers={"X-CSRF-Token": csrf3})
    assert r.status_code == 200
    assert r.json()["password_set"] is False
    assert client.get("/api/v1/settings").status_code == 200  # снова без авторизации
    st = client.get("/api/auth/status").json()
    assert st == {"password_set": False, "authenticated": True, "csrf": None}


def test_device_api_uses_device_token_not_owner_password(client):
    _setup(client)
    client.post("/api/auth/logout")
    # API владельца закрыт
    assert client.post("/api/v1/devices", json={"name": "X"}).status_code == 401
    # а устройство со своим токеном работает
    r = client.post("/api/auth/login", json={"password": PASSWORD})
    csrf = r.json()["csrf"]
    dev = client.post("/api/v1/devices", json={"name": "ESP32", "kind": "esp32"},
                      headers={"X-CSRF-Token": csrf}).json()
    client.post("/api/auth/logout")
    r = client.post("/api/device/telemetry", json={
        "fw": "t", "seq": 1, "readings": [{"ch": 1, "type": "soil_moisture", "value": 40.0}], "relays": {"1": "off"}},
        headers={"Authorization": f"Bearer {dev['token']}"})
    assert r.status_code == 200, r.text
