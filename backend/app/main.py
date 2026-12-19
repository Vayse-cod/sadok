"""Точка входа FastAPI-приложения «Садок»."""
from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager, suppress

from fastapi import Depends, FastAPI, Request
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles

from . import auth, db, irrigation
from .clock import Clock
from .config import VERSION, Settings
from .library import PlantLibrary
from .routers import advice, auth as auth_router, device_api, devices, garden, library, settings_api, watering, weather_api

logger = logging.getLogger("sadik")


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings.from_env()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        settings.db_path.parent.mkdir(parents=True, exist_ok=True)
        db.init_db(settings.db_path)
        app.state.library = PlantLibrary.load(settings.plants_dir)
        app.state.clock = Clock(settings.fake_now)
        app.state.login_attempts = {}
        app.state.last_tick = None
        task = None
        if settings.scheduler_enabled:
            task = asyncio.create_task(irrigation.scheduler_loop(app))
        app.state.scheduler_task = task
        logger.info("Садок %s запущен: %s растений в библиотеке, БД %s", VERSION,
                    app.state.library.total_count, settings.db_path)
        try:
            yield
        finally:
            if task is not None:
                task.cancel()
                with suppress(asyncio.CancelledError):
                    await task

    app = FastAPI(
        title="Садок",
        version=VERSION,
        description="Помощник садовода: библиотека растений, погодные рекомендации и автополив через ESP32.",
        lifespan=lifespan,
    )
    app.state.settings = settings

    # --- API владельца (пароль/сессия/CSRF, если пароль установлен) ---
    app.include_router(auth_router.router)
    owner_dep = [Depends(auth.require_auth)]
    for r in (library.router, garden.router, weather_api.router, advice.router,
              devices.router, watering.router, settings_api.router):
        app.include_router(r, dependencies=owner_dep)

    # --- API контроллера (токен устройства) ---
    app.include_router(device_api.router)

    @app.get("/api/v1/health", dependencies=owner_dep, tags=["system"])
    def health(request: Request) -> dict:
        now = request.app.state.clock.now()
        last_tick = getattr(request.app.state, "last_tick", None)
        return {
            "ok": True,
            "version": VERSION,
            "time": db.iso(now),
            "scheduler_enabled": settings.scheduler_enabled,
            "last_tick_at": last_tick.get("now") if isinstance(last_tick, dict) else None,
            "plants_in_library": request.app.state.library.total_count,
            "library_errors": request.app.state.library.errors,
        }

    @app.get("/health", include_in_schema=False)
    def health_alias(request: Request) -> dict:
        """Публичный health-check для мониторинга и обратного прокси (без данных о саде)."""
        return {"ok": True, "version": VERSION, "time": db.iso(request.app.state.clock.now())}

    # --- PWA (статика без сборки) ---
    frontend = settings.frontend_dir
    if frontend.is_dir():
        app.mount("/static", StaticFiles(directory=str(frontend)), name="static")

        @app.get("/", include_in_schema=False)
        def index() -> FileResponse:
            return FileResponse(frontend / "index.html", headers={"Cache-Control": "no-cache"})

        @app.get("/sw.js", include_in_schema=False)
        def service_worker() -> FileResponse:
            return FileResponse(
                frontend / "sw.js", media_type="application/javascript",
                headers={"Cache-Control": "no-cache", "Service-Worker-Allowed": "/"},
            )

        @app.get("/manifest.webmanifest", include_in_schema=False)
        def manifest() -> FileResponse:
            return FileResponse(frontend / "manifest.webmanifest", media_type="application/manifest+json")

        @app.get("/favicon.ico", include_in_schema=False)
        def favicon() -> FileResponse:
            icon = frontend / "icons" / "icon-192.png"
            if icon.is_file():
                return FileResponse(icon, media_type="image/png")
            return FileResponse(frontend / "icons" / "icon.svg", media_type="image/svg+xml")

    return app


app = create_app()
