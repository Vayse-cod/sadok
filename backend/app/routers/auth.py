"""Аутентификация владельца: статус, первичная установка пароля, вход/выход, смена пароля."""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Request, Response, status

from .. import auth, db
from ..schemas import AuthSetupIn, LoginIn, PasswordChangeIn

router = APIRouter(prefix="/api/auth", tags=["auth"])

MAX_LOGIN_FAILURES = 5
LOGIN_WINDOW_SEC = 900


def _now(request: Request) -> datetime:
    return request.app.state.clock.now()


def _client_ip(request: Request) -> str:
    return getattr(request.client, "host", None) or "unknown"


def _set_session_cookie(response: Response, token: str) -> None:
    response.set_cookie(
        key=auth.SESSION_COOKIE, value=token, httponly=True, samesite="lax",
        max_age=auth.SESSION_TTL_DAYS * 86400, path="/",
    )


def _current_session(request: Request, conn) -> dict[str, Any] | None:
    return auth.get_session(conn, request.cookies.get(auth.SESSION_COOKIE), _now(request))


def _too_many_attempts(request: Request) -> bool:
    attempts: dict[str, list[float]] = request.app.state.login_attempts
    ip = _client_ip(request)
    now_ts = _now(request).timestamp()
    recent = [t for t in attempts.get(ip, []) if now_ts - t < LOGIN_WINDOW_SEC]
    attempts[ip] = recent
    return len(recent) >= MAX_LOGIN_FAILURES


def _record_failure(request: Request) -> None:
    attempts: dict[str, list[float]] = request.app.state.login_attempts
    ip = _client_ip(request)
    attempts.setdefault(ip, []).append(_now(request).timestamp())


@router.get("/status")
def auth_status(request: Request, response: Response) -> dict[str, Any]:
    conn = db.connect(request.app.state.settings.db_path)
    try:
        is_set = auth.password_is_set(conn)
        session = _current_session(request, conn) if is_set else None
        response.headers["Cache-Control"] = "no-store"
        return {
            "password_set": is_set,
            "authenticated": (not is_set) or session is not None,
            "csrf": session["csrf"] if session else None,
        }
    finally:
        conn.close()


@router.post("/setup")
def auth_setup(body: AuthSetupIn, request: Request, response: Response) -> dict[str, Any]:
    conn = db.connect(request.app.state.settings.db_path)
    try:
        if auth.password_is_set(conn):
            raise HTTPException(status.HTTP_409_CONFLICT, "Пароль уже установлен — выполните вход")
        auth.set_password(conn, body.password)
        now = _now(request)
        session = auth.create_session(conn, now)
        db.log_event(conn, now, "auth", "Установлен пароль владельца")
        conn.commit()
        _set_session_cookie(response, session["token"])
        return {"ok": True, "csrf": session["csrf"]}
    finally:
        conn.close()


@router.post("/login")
def auth_login(body: LoginIn, request: Request, response: Response) -> dict[str, Any]:
    conn = db.connect(request.app.state.settings.db_path)
    try:
        stored = db.get_setting(conn, "auth_password_hash")
        if not stored:
            raise HTTPException(status.HTTP_400_BAD_REQUEST, "Пароль ещё не установлен")
        if _too_many_attempts(request):
            raise HTTPException(status.HTTP_429_TOO_MANY_REQUESTS, "Слишком много попыток входа. Попробуйте через 15 минут.")
        if not auth.verify_password(body.password, stored):
            _record_failure(request)
            raise HTTPException(status.HTTP_401_UNAUTHORIZED, "Неверный пароль")
        request.app.state.login_attempts.pop(_client_ip(request), None)
        now = _now(request)
        session = auth.create_session(conn, now)
        conn.commit()
        _set_session_cookie(response, session["token"])
        return {"ok": True, "csrf": session["csrf"]}
    finally:
        conn.close()


@router.post("/logout")
def auth_logout(request: Request, response: Response) -> dict[str, Any]:
    conn = db.connect(request.app.state.settings.db_path)
    try:
        auth.delete_session(conn, request.cookies.get(auth.SESSION_COOKIE))
        conn.commit()
        response.delete_cookie(auth.SESSION_COOKIE, path="/")
        return {"ok": True}
    finally:
        conn.close()


@router.post("/password")
def auth_change_password(body: PasswordChangeIn, request: Request, response: Response) -> dict[str, Any]:
    """Смена пароля (нужна активная сессия и CSRF-заголовок). Пустой new_password снимает пароль."""
    auth.require_auth(request)  # проверка сессии и CSRF
    conn = db.connect(request.app.state.settings.db_path)
    try:
        stored = db.get_setting(conn, "auth_password_hash")
        if not stored:
            raise HTTPException(status.HTTP_400_BAD_REQUEST, "Пароль не установлен — используйте /api/auth/setup")
        if not auth.verify_password(body.current_password, stored):
            raise HTTPException(status.HTTP_403_FORBIDDEN, "Неверный текущий пароль")
        now = _now(request)
        if body.new_password == "":
            auth.remove_password(conn)
            db.log_event(conn, now, "auth", "Пароль владельца снят")
            conn.commit()
            response.delete_cookie(auth.SESSION_COOKIE, path="/")
            return {"ok": True, "password_set": False, "csrf": None}
        if len(body.new_password) < auth.MIN_PASSWORD_LEN:
            raise HTTPException(status.HTTP_422_UNPROCESSABLE_CONTENT, "Новый пароль слишком короткий (минимум 8 символов)")
        auth.set_password(conn, body.new_password)
        conn.execute("DELETE FROM sessions")
        session = auth.create_session(conn, now)
        db.log_event(conn, now, "auth", "Пароль владельца изменён")
        conn.commit()
        _set_session_cookie(response, session["token"])
        return {"ok": True, "password_set": True, "csrf": session["csrf"]}
    finally:
        conn.close()
