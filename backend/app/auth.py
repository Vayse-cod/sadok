"""Аутентификация: пароль владельца (PBKDF2), сессии в cookie, CSRF, токены устройств."""
from __future__ import annotations

import hashlib
import hmac
import secrets
from datetime import datetime, timedelta, timezone
from typing import Any

from fastapi import HTTPException, Request, status

from . import db

SESSION_COOKIE = "sadik_session"
SESSION_TTL_DAYS = 30
PBKDF2_ITERATIONS = 600_000
MIN_PASSWORD_LEN = 8


# ---------- пароль ----------

def hash_password(password: str) -> str:
    salt = secrets.token_bytes(16)
    dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, PBKDF2_ITERATIONS)
    return f"pbkdf2_sha256${PBKDF2_ITERATIONS}${salt.hex()}${dk.hex()}"


def verify_password(password: str, stored: str | None) -> bool:
    if not stored:
        return False
    try:
        algo, iterations, salt_hex, hash_hex = stored.split("$")
        if algo != "pbkdf2_sha256":
            return False
        dk = hashlib.pbkdf2_hmac(
            "sha256", password.encode("utf-8"), bytes.fromhex(salt_hex), int(iterations)
        )
        return hmac.compare_digest(dk.hex(), hash_hex)
    except (ValueError, TypeError):
        return False


def password_is_set(conn) -> bool:
    return bool(db.get_setting(conn, "auth_password_hash"))


def set_password(conn, password: str) -> None:
    if len(password) < MIN_PASSWORD_LEN:
        raise ValueError(f"Пароль должен быть не короче {MIN_PASSWORD_LEN} символов")
    db.set_setting(conn, "auth_password_hash", hash_password(password))


def remove_password(conn) -> None:
    conn.execute("DELETE FROM settings WHERE key = 'auth_password_hash'")
    conn.execute("DELETE FROM sessions")


# ---------- сессии ----------

def _token_hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def create_session(conn, now: datetime) -> dict[str, Any]:
    token = secrets.token_urlsafe(32)
    csrf = secrets.token_urlsafe(24)
    expires = now + timedelta(days=SESSION_TTL_DAYS)
    conn.execute(
        "INSERT INTO sessions(token_hash, created_at, expires_at, csrf) VALUES(?,?,?,?)",
        (_token_hash(token), db.iso(now), db.iso(expires), csrf),
    )
    # заодно чистим просроченные сессии
    conn.execute("DELETE FROM sessions WHERE expires_at < ?", (db.iso(now),))
    return {"token": token, "csrf": csrf, "expires_at": db.iso(expires)}


def get_session(conn, token: str | None, now: datetime) -> dict[str, Any] | None:
    if not token:
        return None
    row = conn.execute(
        "SELECT token_hash, expires_at, csrf FROM sessions WHERE token_hash = ?",
        (_token_hash(token),),
    ).fetchone()
    if row is None:
        return None
    if datetime.fromisoformat(row["expires_at"]) <= now.astimezone(timezone.utc):
        conn.execute("DELETE FROM sessions WHERE token_hash = ?", (row["token_hash"],))
        conn.commit()
        return None
    return dict(row)


def delete_session(conn, token: str | None) -> None:
    if token:
        conn.execute("DELETE FROM sessions WHERE token_hash = ?", (_token_hash(token),))


# ---------- зависимости FastAPI ----------

def _now(request: Request) -> datetime:
    return request.app.state.clock.now()


def require_auth(request: Request) -> dict[str, Any] | None:
    """Защита /api/v1: если пароль задан — нужна сессия; для мутаций — CSRF-заголовок."""
    settings = request.app.state.settings
    conn = db.connect(settings.db_path)
    try:
        if not password_is_set(conn):
            return None
        session = get_session(conn, request.cookies.get(SESSION_COOKIE), _now(request))
        if session is None:
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Требуется вход в приложение")
        if request.method not in ("GET", "HEAD", "OPTIONS"):
            csrf = request.headers.get("X-CSRF-Token") or ""
            if not csrf or not hmac.compare_digest(csrf, session["csrf"]):
                raise HTTPException(status.HTTP_403_FORBIDDEN, "Неверный или отсутствующий CSRF-токен")
        return session
    finally:
        conn.close()


def device_token_hash(token: str) -> str:
    return _token_hash(token)


def require_device(request: Request) -> dict[str, Any]:
    """Защита /api/device: заголовок Authorization: Bearer <токен устройства>."""
    token = ""
    auth_header = request.headers.get("authorization") or ""
    if auth_header.lower().startswith("bearer "):
        token = auth_header[7:].strip()
    if not token:
        token = (request.headers.get("x-device-token") or "").strip()
    if not token:
        raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Нужен токен устройства")
    conn = db.connect(request.app.state.settings.db_path)
    try:
        row = conn.execute(
            "SELECT * FROM devices WHERE token_hash = ?", (device_token_hash(token),)
        ).fetchone()
        if row is None:
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Неизвестный токен устройства")
        return dict(row)
    finally:
        conn.close()


def generate_device_token() -> str:
    return "sdk_" + secrets.token_urlsafe(32)
