"""Рекомендательный движок «Садка»: чистая функция без обращений к БД и сети.

Вход: растения сада, зоны с влажностью почвы, нормализованный прогноз погоды,
журнал ухода, текущее время и часовой пояс.
Выход: отсортированный список карточек-рекомендаций.
"""
from __future__ import annotations

from datetime import date, datetime, time, timedelta, timezone
from typing import Any
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from .db import DEFAULT_WATERING_CONFIG, parse_dt
from .library import frost_active_threshold

PRIORITY_LABELS = {1: "Срочно", 2: "Важно", 3: "Рекомендуется", 4: "К сведению"}

CATEGORY_LABELS = {
    "frost": "Заморозки",
    "heat": "Жара",
    "watering": "Полив",
    "soil": "Почва",
    "sensor": "Датчики",
    "disease": "Болезни",
    "pest": "Вредители",
    "feeding": "Подкормка",
    "pruning": "Обрезка",
    "seasonal": "Сезонные работы",
    "weather": "Погода",
    "settings": "Настройки",
    "garden": "Сад",
    "shelter": "Укрытие",
}

CATEGORY_ORDER = {c: i for i, c in enumerate(
    ["frost", "watering", "heat", "disease", "soil", "sensor", "feeding", "pruning", "pest", "seasonal", "weather", "settings", "garden", "shelter"]
)}

MONTHS_NOM = ["", "январь", "февраль", "март", "апрель", "май", "июнь",
              "июль", "август", "сентябрь", "октябрь", "ноябрь", "декабрь"]
MONTHS_GEN = ["", "января", "февраля", "марта", "апреля", "мая", "июня",
              "июля", "августа", "сентября", "октября", "ноября", "декабря"]

# Ориентир объёма одного обильного полива, л/м², по потребности культуры.
WATER_LITERS_PER_M2 = {"high": 15, "medium": 10, "low": 6}

ACTIVE_MONTHS = range(4, 10)          # апрель–сентябрь: вегетация и защита
FROST_MONTHS = range(3, 11)           # март–октябрь: заморозки опасны для активных частей
OVERWATER_DEFAULT = 75.0

MORNING_OR_EVENING = "Утром (до 10:00) или вечером (после 18:00)"


def get_tz(tz_name: str | None):
    if tz_name:
        try:
            return ZoneInfo(tz_name)
        except (ZoneInfoNotFoundError, ValueError):
            pass
    return timezone(timedelta(hours=3))  # запасной вариант — Москва


def fmt_c(value: float | None) -> str:
    if value is None:
        return "—"
    v = int(round(float(value)))
    if v > 0:
        return f"+{v} °C"
    if v < 0:
        return f"−{abs(v)} °C"
    return "0 °C"


def names_list(names: list[str], limit: int | None = None) -> str:
    names = [n for n in names if n]
    if not names:
        return ""
    if limit is not None and len(names) > limit:
        shown = names[:limit]
        return f"{', '.join(shown)} и ещё {len(names) - limit}"
    if len(names) == 1:
        return names[0]
    return f"{', '.join(names[:-1])} и {names[-1]}"


def _russian_plural(n: int, one: str, few: str, many: str) -> str:
    n10, n100 = n % 10, n % 100
    if n10 == 1 and n100 != 11:
        return one
    if 2 <= n10 <= 4 and not (12 <= n100 <= 14):
        return few
    return many


def _bucket_dt(raw_time: str, tzinfo) -> datetime:
    dt = datetime.fromisoformat(str(raw_time).replace("Z", "+00:00"))
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=tzinfo)
    return dt.astimezone(tzinfo)


# ---------- метрики погоды ----------

def _find_spray_window(hourly: list[tuple[datetime, dict]], now_local: datetime) -> tuple[dict | None, str]:
    """Ищет ближайшее сухое безветренное окно 18:00–22:00 (сегодня или завтра)."""
    tz = now_local.tzinfo
    by_dt = {dt: h for dt, h in hourly}
    last_reason = "нет подходящего окна в ближайшие 2 дня"
    for day_offset in (0, 1):
        day = now_local.date() + timedelta(days=day_offset)
        block_start = datetime.combine(day, time(18, 0), tzinfo=tz)
        block_end = datetime.combine(day, time(22, 0), tzinfo=tz)
        if now_local >= block_end:
            continue
        buckets = [datetime.combine(day, time(h, 0), tzinfo=tz) for h in (18, 19, 20, 21)]
        relevant = [b for b in buckets if b + timedelta(hours=1) > now_local]
        ok, reason = True, None
        for b in relevant:
            h = by_dt.get(b)
            if h is None:
                ok, reason = False, "нет данных на вечер"
                break
            t = h.get("temperature_2m")
            wind = float(h.get("wind_speed") or 0)
            pr = float(h.get("precip") or 0)
            pp = float(h.get("precip_prob") or 0)
            if t is None or not (8 <= float(t) <= 26):
                ok, reason = False, ("температура " + fmt_c(t)) if t is not None else "нет данных о температуре"
                break
            if wind > 5:
                ok, reason = False, f"ветер до {wind:.0f} м/с"
                break
            if pr > 0.3:
                ok, reason = False, "дождь"
                break
            if pp > 50:
                ok, reason = False, f"вероятность дождя {pp:.0f}%"
                break
        if ok:
            after = [buckets[-1] + timedelta(hours=k) for k in range(1, 5)]
            after_precip = sum(float((by_dt.get(b) or {}).get("precip") or 0) for b in after)
            after_prob = max([float((by_dt.get(b) or {}).get("precip_prob") or 0) for b in after], default=0.0)
            if after_precip >= 3.0 or after_prob > 60:
                ok, reason = False, "ночью ожидается дождь"
        if ok:
            label_day = "Сегодня" if day == now_local.date() else "Завтра"
            return {
                "start": block_start,
                "end": block_end,
                "date": day.isoformat(),
                "label": f"{label_day} 18:00–22:00",
            }, ""
        last_reason = reason or last_reason
    return None, last_reason


def compute_metrics(weather: dict[str, Any] | None, now_local: datetime, cfg: dict[str, Any] | None = None) -> dict[str, Any]:
    """Считает погодные показатели для правил: минимумы/максимумы, осадки, окно обработки."""
    cfg = cfg or {}
    empty: dict[str, Any] = {
        "tmin_24h": None, "tmax_24h": None, "tmin_48h": None,
        "precip_12h": 0.0, "prob_12h": 0.0, "precip_24h": 0.0, "prob_24h": 0.0,
        "rain_h": 0.0, "rain_prob_h": 0.0, "rain_soon": False,
        "wind_max_12h": 0.0, "rh_max_24h": 0.0, "current_temp": None, "current_precip": 0.0,
        "precip_next_7d": 0.0, "spray_window": None, "spray_block_reason": "",
    }
    if not weather:
        return empty
    tz = now_local.tzinfo
    hourly: list[tuple[datetime, dict]] = []
    for h in weather.get("hourly") or []:
        try:
            dt = _bucket_dt(h.get("time"), tz)
        except (TypeError, ValueError):
            continue
        hourly.append((dt, h))
    hourly.sort(key=lambda x: x[0])

    rain_h = int(cfg.get("rain_lookahead_hours", DEFAULT_WATERING_CONFIG["rain_lookahead_hours"]))

    def window(hours_ahead: float) -> list[dict]:
        end = now_local + timedelta(hours=hours_ahead)
        return [h for dt, h in hourly if dt + timedelta(hours=1) > now_local and dt < end]

    w_rain = window(rain_h)
    w12 = window(12)
    w24 = window(24)
    w48 = window(48)

    def temps(items: list[dict]) -> list[float]:
        return [float(h["temperature_2m"]) for h in items if h.get("temperature_2m") is not None]

    daily = weather.get("daily") or []
    today = next((d for d in daily if d.get("date") == now_local.date().isoformat()), None)

    t24 = temps(w24)
    t48 = temps(w48)
    tmin_24 = min(t24) if t24 else (today or {}).get("temp_min")
    tmax_24 = max(t24) if t24 else (today or {}).get("temp_max")
    if t48:
        tmin_48 = min(t48)
    else:
        upcoming = [d.get("temp_min") for d in daily if (d.get("date") or "") >= now_local.date().isoformat()][:2]
        upcoming = [float(x) for x in upcoming if x is not None]
        tmin_48 = min(upcoming) if upcoming else tmin_24

    cur = weather.get("current") or {}

    def total(items: list[dict]) -> float:
        return round(sum(float(h.get("precip") or 0) for h in items), 2)

    def prob(items: list[dict]) -> float:
        vals = [float(h.get("precip_prob") or 0) for h in items]
        return max(vals) if vals else 0.0

    def wind(items: list[dict]) -> float:
        vals = [float(h.get("wind_speed") or 0) for h in items if h.get("wind_speed") is not None]
        return max(vals) if vals else 0.0

    def humidity(items: list[dict]) -> float:
        vals = [float(h.get("humidity") or 0) for h in items if h.get("humidity") is not None]
        return max(vals) if vals else 0.0

    precip_12 = total(w12)
    prob_12 = prob(w12)
    rain_mm = float(cfg.get("rain_mm_threshold", DEFAULT_WATERING_CONFIG["rain_mm_threshold"]))
    rain_prob = float(cfg.get("rain_prob_threshold", DEFAULT_WATERING_CONFIG["rain_prob_threshold"]))
    rain_soon = (total(w_rain) >= rain_mm) or (prob(w_rain) >= rain_prob)

    today_iso = now_local.date().isoformat()
    upcoming_days = [d for d in daily if (d.get("date") or "") >= today_iso][:7]
    precip_7d = round(sum(float(d.get("precip_sum") or 0) for d in upcoming_days), 2) if upcoming_days else 0.0

    spray_window, spray_reason = _find_spray_window(hourly, now_local)

    return {
        "tmin_24h": tmin_24, "tmax_24h": tmax_24, "tmin_48h": tmin_48,
        "precip_12h": precip_12, "prob_12h": prob_12,
        "precip_24h": total(w24), "prob_24h": prob(w24),
        "rain_h": total(w_rain), "rain_prob_h": prob(w_rain), "rain_soon": rain_soon,
        "wind_max_12h": wind(w12), "rh_max_24h": humidity(w24),
        "current_temp": cur.get("temperature") if cur.get("temperature") is not None else (t24[0] if t24 else None),
        "current_precip": float(cur.get("precipitation") or 0),
        "precip_next_7d": precip_7d,
        "spray_window": spray_window,
        "spray_block_reason": spray_reason,
    }


# ---------- работа с журналом ухода ----------

def _care_has(care_log: list[dict[str, Any]], kinds: set[str], since: datetime,
              plant_id: str | None = None) -> bool:
    for entry in care_log:
        if entry.get("kind") not in kinds:
            continue
        ts = parse_dt(entry.get("ts"))
        if ts is None or ts < since:
            continue
        if plant_id is not None and entry.get("plant_id") != plant_id:
            continue
        return True
    return False


# ---------- окна полива ----------

def _parse_hhmm(value: str, default: time) -> time:
    try:
        hh, mm = str(value).split(":")
        return time(int(hh), int(mm))
    except (ValueError, AttributeError):
        return default


def zone_windows(zone: dict[str, Any]) -> list[tuple[time, time]]:
    windows = []
    for s_key, e_key, s_def, e_def in (
        ("window1_start", "window1_end", "06:00", "09:00"),
        ("window2_start", "window2_end", "18:00", "21:00"),
    ):
        start = _parse_hhmm(zone.get(s_key) or s_def, _parse_hhmm(s_def, time(6, 0)))
        end = _parse_hhmm(zone.get(e_key) or e_def, _parse_hhmm(e_def, time(9, 0)))
        if start != end:
            windows.append((start, end))
    return windows


def in_watering_window(now_local: datetime, zone: dict[str, Any]) -> bool:
    t = now_local.time()
    for start, end in zone_windows(zone):
        if start <= end:
            if start <= t < end:
                return True
        else:  # окно через полночь
            if t >= start or t < end:
                return True
    return False


def next_watering_window_label(now_local: datetime, zone: dict[str, Any]) -> str:
    """'сейчас (до 09:00)' или 'сегодня 18:00–21:00' / 'завтра 06:00–09:00'."""
    windows = zone_windows(zone)
    if not windows:
        return "окна полива не заданы"
    t = now_local.time()
    candidates: list[tuple[datetime, datetime, time, time]] = []
    for day_offset in (0, 1, 2):
        day = now_local.date() + timedelta(days=day_offset)
        for start, end in windows:
            s = datetime.combine(day, start, tzinfo=now_local.tzinfo)
            e = datetime.combine(day, end, tzinfo=now_local.tzinfo)
            if e <= s:
                e += timedelta(days=1)
            if now_local < e:
                candidates.append((s, e, start, end))
    if not candidates:
        return "нет окна"
    candidates.sort(key=lambda x: x[0])
    s, e, start, end = candidates[0]
    if s <= now_local < e:
        return f"сейчас (до {end.strftime('%H:%M')})"
    label_day = "сегодня" if s.date() == now_local.date() else "завтра"
    return f"{label_day} {start.strftime('%H:%M')}–{end.strftime('%H:%M')}"


# ---------- основной движок ----------

def build_recommendations(
    *,
    plants: list[dict[str, Any]],
    zones: list[dict[str, Any]] | None = None,
    weather: dict[str, Any] | None = None,
    weather_error: str | None = None,
    now: datetime,
    tz_name: str | None = None,
    care_log: list[dict[str, Any]] | None = None,
    cfg: dict[str, Any] | None = None,
    location_set: bool = True,
) -> list[dict[str, Any]]:
    """Собирает рекомендации.

    plants: [{"instance_id", "plant" (профиль из библиотеки), "zone_id", "zone_name", "nickname"}]
    zones:  [{"zone_id", "zone_name", "moisture", "moisture_age_min", "moisture_min",
              "moisture_target", "auto_enabled", окна полива...}]
    """
    cfg = {**DEFAULT_WATERING_CONFIG, **(cfg or {})}
    care_log = care_log or []
    zones = zones or []
    if now.tzinfo is None:
        now = now.replace(tzinfo=timezone.utc)
    now_local = now.astimezone(get_tz(tz_name))
    today = now_local.date()
    month = now_local.month
    cards: list[dict[str, Any]] = []

    def add(rule: str, priority: int, category: str, title: str, detail: str, reason: str,
            actions: list[str] | None = None, *, plant_ids: list[str] | None = None,
            plant_names: list[str] | None = None, zone_id: int | None = None,
            zone_name: str | None = None, time_window: str | None = None,
            done_kind: str | None = None) -> None:
        cards.append({
            "rule": rule,
            "priority": priority,
            "priority_label": PRIORITY_LABELS.get(priority, ""),
            "category": category,
            "category_label": CATEGORY_LABELS.get(category, category),
            "title": title,
            "detail": detail,
            "reason": reason,
            "actions": actions or [],
            "plants": plant_ids or [],
            "plant_names": plant_names or [],
            "zone_id": zone_id,
            "zone_name": zone_name,
            "time_window": time_window,
            "done_kind": done_kind,
            "date": today.isoformat(),
        })

    # --- уникальные растения сада (по видам) ---
    unique: dict[str, dict[str, Any]] = {}
    for gp in plants:
        prof = gp.get("plant") or {}
        pid = prof.get("id")
        if pid and pid not in unique:
            unique[pid] = prof
    profiles = list(unique.values())
    plant_names_all = [str(p.get("name", p["id"])) for p in profiles]

    # --- зоны (включая «Без зоны» для растений без привязки) ---
    zone_map: dict[int | None, dict[str, Any]] = {}
    for z in zones:
        zid = z.get("zone_id")
        item = dict(z)
        item.setdefault("zone_name", "Без зоны" if zid is None else f"Зона {zid}")
        item.setdefault("moisture", None)
        item.setdefault("moisture_age_min", None)
        item.setdefault("moisture_min", 30.0)
        item.setdefault("moisture_target", 45.0)
        item.setdefault("auto_enabled", True)
        zone_map[zid] = item
    for gp in plants:
        zid = gp.get("zone_id")
        if zid not in zone_map:
            zone_map[zid] = {
                "zone_id": zid,
                "zone_name": gp.get("zone_name") or ("Без зоны" if zid is None else f"Зона {zid}"),
                "moisture": None, "moisture_age_min": None,
                "moisture_min": 30.0, "moisture_target": 45.0, "auto_enabled": True,
            }

    # --- служебные карточки: место, погода, пустой сад ---
    if not location_set:
        add("setup_location", 2, "settings", "Укажите место сада",
            "Без координат не получится построить прогноз погоды и рекомендации по поливу, обработкам и укрытию.",
            "Местоположение сада не задано.",
            ["Откройте «Настройки» → «Местоположение»",
             "Найдите свой населённый пункт по названию или введите координаты вручную"],
            time_window="Пару минут")

    if not profiles:
        add("garden_empty", 3, "garden", "Добавьте растения в «Мой сад»",
            "Пока в саду не отмечено ни одной культуры. Добавьте растения из библиотеки — и рекомендации станут персональными.",
            "Список растений сада пуст.",
            ["Откройте «Библиотека» и выберите культуры по группе",
             "Нажмите «В мой сад» и укажите зону полива",
             "Вернитесь на вкладку «Сегодня» — рекомендации обновятся"],
            time_window="С чего начать")

    if location_set and weather is None:
        add("weather_unavailable", 2, "weather", "Прогноз погоды недоступен",
            (weather_error or "Не удалось получить прогноз.") +
            " Рекомендации по заморозкам, жаре, обработкам и болезням временно не рассчитываются.",
            "Нет данных Open-Meteo и нет сохранённого кеша.",
            ["Проверьте подключение сервера к интернету",
             "Убедитесь, что координаты сада указаны верно",
             "Нажмите «Обновить прогноз» чуть позже"],
            time_window="Проверьте настройки")

    if weather is not None:
        expires_raw = weather.get("expires_at")
        fetched_raw = weather.get("fetched_at")
        stale = bool(weather.get("stale"))
        if expires_raw:
            try:
                stale = stale or now > datetime.fromisoformat(expires_raw)
            except ValueError:
                pass
        if stale:
            when_txt = ""
            if fetched_raw:
                try:
                    when_txt = " Данные от " + datetime.fromisoformat(fetched_raw).astimezone(now_local.tzinfo).strftime("%d.%m %H:%M") + "."
                except ValueError:
                    pass
            add("weather_stale", 4, "weather", "Прогноз погоды устарел",
                (weather_error or "Свежий прогноз получить не удалось.") + when_txt +
                " Рекомендации по погоде основаны на последнем доступном прогнозе.",
                "Кеш прогноза старше допустимого срока.",
                ["Проверьте интернет на устройстве, где запущен сервер",
                 "Обновите прогноз на вкладке «Сегодня»"],
                time_window=None)

    metrics = compute_metrics(weather, now_local, cfg) if weather is not None else compute_metrics(None, now_local, cfg)
    has_weather = weather is not None and metrics["tmin_24h"] is not None

    # ================= ПРАВИЛА =================
    frost_affected: list[tuple[dict, float]] = []
    feeding_cards_for: set[str] = set()
    pruning_cards_for: set[str] = set()

    # --- 1. Заморозки (P1) ---
    if has_weather and profiles and month in FROST_MONTHS:
        tmin = float(metrics["tmin_24h"])
        for prof in profiles:
            threshold = frost_active_threshold(prof)
            if tmin <= threshold:
                frost_affected.append((prof, threshold))
        if frost_affected:
            affected_ids = [str(p["id"]) for p, _ in frost_affected]
            affected_names = [str(p.get("name", p["id"])) for p, _ in frost_affected]
            night = "Сегодня вечером" if now_local.hour < 18 else "В ближайшие часы"
            if now_local.hour >= 6 and now_local.hour < 12:
                night = "Следующей ночью"
            add("frost", 1, "frost",
                f"Заморозок до {fmt_c(tmin)}: укройте растения ({len(frost_affected)})",
                f"Ночью ожидается до {fmt_c(tmin)}. Повреждаются активные побеги, цветы и завязи: " +
                "; ".join(f"{p.get('name')} (порог {fmt_c(th)})" for p, th in frost_affected) + ".",
                f"Минимальная температура ближайших 24 часов: {fmt_c(tmin)}.",
                ["На вечер укройте посадки агротканью (спанбонд 30–60 г/м²) или плёнкой на дугах",
                 "Контейнеры и горшки занесите в помещение или теплицу",
                 "Землянику, розы, виноград и молодые посадки укройте особенно тщательно",
                 "Утром снимите укрытие и проветрите растения, когда температура поднимется выше 0 °C"],
                plant_ids=affected_ids, plant_names=affected_names,
                time_window=f"{night} 18:00–20:00" if now_local.hour < 18 else "До наступления темноты",
                done_kind="cover")

    # --- 2. Жара (P2) ---
    if has_weather and profiles:
        tmax = float(metrics["tmax_24h"])
        heat_affected = [p for p in profiles if tmax >= float(p.get("heat_sensitive_above_c", 32))]
        if heat_affected:
            heat_affected.sort(key=lambda p: float(p.get("heat_sensitive_above_c", 32)))
            parts = [f"{p.get('name')} (порог {fmt_c(p.get('heat_sensitive_above_c', 32))})" for p in heat_affected[:5]]
            more = f" и ещё {len(heat_affected) - 5}" if len(heat_affected) > 5 else ""
            add("heat", 2, "heat",
                f"Жара до {fmt_c(tmax)}: защитите {_russian_plural(len(heat_affected), 'культуру', 'культуры', 'культур')}",
                "Высокая температура угнетает: " + ", ".join(parts) + more + ". " +
                ("Дождя в ближайшие часы не ожидается. " if not metrics["rain_soon"] else "") +
                "Поливайте только утром или вечером, замульчируйте почву и притените теплицы.",
                f"Максимум ближайших 24 часов: {fmt_c(tmax)}; порог культуры — температура, выше которой растению нужна защита.",
                ["Полейте утром до 10:00 или вечером после 18:00 — днём полив неэффективен и опасен для листьев",
                 "Замульчируйте почву соломой, скошенной травой или агротканью",
                 "Притените теплицы сеткой, проветривайте их утром и вечером",
                 "Не подкармливайте и не опрыскивайте растения в жару"],
                plant_ids=[str(p["id"]) for p in heat_affected],
                plant_names=[str(p.get("name", p["id"])) for p in heat_affected],
                time_window="Сегодня до 10:00 или после 18:00")

    # --- 3. Полив по датчикам / погоде ---
    fresh_age_max = float(cfg.get("sensor_max_age_min", 45))
    for zid, z in sorted(zone_map.items(), key=lambda kv: (kv[0] is None, kv[0] or 0)):
        z_plants = [gp["plant"] for gp in plants if gp.get("zone_id") == zid and gp.get("plant")]
        if not z_plants and zid is None:
            continue
        z_unique = {str(p["id"]): p for p in z_plants}
        z_plant_list = list(z_unique.values())
        z_plant_ids = [str(p["id"]) for p in z_plant_list]
        z_plant_names = [str(p.get("name", p["id"])) for p in z_plant_list]
        zname = str(z.get("zone_name") or "Без зоны")
        moisture = z.get("moisture")
        age = z.get("moisture_age_min")
        mmin = float(z.get("moisture_min", 30.0))
        target = float(z.get("moisture_target", 45.0))
        fresh = moisture is not None and age is not None and float(age) <= fresh_age_max
        liters = max([WATER_LITERS_PER_M2.get(str((p.get("water") or {}).get("need", "medium")), 10) for p in z_plant_list] or [10])

        if moisture is not None and age is not None and not fresh:
            add("sensor_stale", 3, "sensor",
                f"Датчик влажности зоны «{zname}» не передаёт данные",
                f"Последний замер был {float(age):.0f} мин назад (допустимо не более {fresh_age_max:.0f} мин). "
                "Автополив по датчику приостановлен, пока данные не обновятся.",
                f"Влажность {float(moisture):.0f}%, но замер устарел.",
                ["Проверьте питание контроллера и уровень сигнала Wi-Fi",
                 "Проверьте разъём и кабель датчика влажности",
                 "Перезагрузите контроллер, если телеметрия не появилась"],
                zone_id=zid, zone_name=zname, time_window="Проверьте сегодня")

        if fresh:
            moisture = float(moisture)
            age = float(age)
            fresh_note = f"Датчик влажности (замер {age:.0f} мин назад): {moisture:.0f}%."
            if moisture <= mmin:
                if z.get("watering_now"):
                    pass  # полив уже идёт или команда в очереди — не дублируем карточку «Полейте»
                elif metrics["rain_soon"] and moisture > mmin - 15:
                    add("rain_skip_watering", 4, "watering",
                        f"Дождь ожидается — полив зоны «{zname}» можно отложить",
                        f"Влажность почвы {moisture:.0f}% при пороге {mmin:.0f}%, но в ближайшие {int(cfg.get('rain_lookahead_hours', 12))} ч "
                        f"ожидается дождь до {metrics['rain_h']:.1f} мм (вероятность до {metrics['rain_prob_h']:.0f}%). "
                        "Проверьте влажность после дождя.",
                        fresh_note + f" Прогноз осадков: {metrics['rain_h']:.1f} мм, вероятность {metrics['rain_prob_h']:.0f}%.",
                        ["Проверьте влажность почвы после дождя",
                         f"Если дождя не будет, полейте зону «{zname}» — ориентир {liters} л/м²"],
                        plant_ids=z_plant_ids, plant_names=z_plant_names,
                        zone_id=zid, zone_name=zname, time_window="После дождя")
                else:
                    auto_on = bool(z.get("auto_enabled", True)) and bool(cfg.get("enabled", True))
                    win = next_watering_window_label(now_local, z)
                    if auto_on:
                        auto_text = f"Автополив включён: ближайшее окно — {win}. Убедитесь, что контроллер онлайн и подача воды открыта."
                    elif not bool(z.get("auto_enabled", True)):
                        auto_text = "Автополив для зоны выключен — полейте вручную."
                    else:
                        auto_text = "Автополив сейчас на паузе — полейте вручную."
                    add("watering_need", 1, "watering",
                        f"Полейте зону «{zname}»: влажность {moisture:.0f}%",
                        f"Влажность почвы на пороге или ниже: {moisture:.0f}% при пороге {mmin:.0f}% (цель {target:.0f}%). {auto_text} Ориентир обильного полива — {liters} л/м².",
                        fresh_note + f" Порог для зоны — {mmin:.0f}%, цель — {target:.0f}%.",
                        ["Полейте под корень утром (до 10:00) или вечером (после 18:00)",
                         f"Ориентир: {liters} л/м²; для тяжёлой почвы лучше полить меньшим объёмом, но проверить влажность",
                         "Не лейте воду на листья — это провоцирует грибные болезни",
                         "После полива проверьте влажность через 15–30 минут"],
                        plant_ids=z_plant_ids, plant_names=z_plant_names,
                        zone_id=zid, zone_name=zname, time_window=win,
                        done_kind=None)
            else:
                over = max(OVERWATER_DEFAULT, target + 15)
                if moisture >= over:
                    add("overwater", 2, "soil",
                        f"Переувлажнение почвы в зоне «{zname}»: {moisture:.0f}%",
                        f"Влажность выше безопасного уровня ({over:.0f}%). Не поливайте: застой воды губит корни и провоцирует гнили. "
                        "Если влажность не падает — проверьте дренаж и калибровку датчика.",
                        f"Влажность {moisture:.0f}% при цели {target:.0f}%.",
                        ["Отключите автополив зоны до снижения влажности",
                         "Проверьте дренаж и не застаивается ли вода",
                         "Проверьте калибровку датчика («сухо/мокро»)",
                         "Временно прикройте посадки от дождя, если осадки затяжные"],
                        plant_ids=z_plant_ids, plant_names=z_plant_names,
                        zone_id=zid, zone_name=zname, time_window="Сегодня")
        elif moisture is None:
            # Датчика нет вовсе — грубая оценка по погоде. Если же замер есть, но устарел,
            # показываем только предупреждение о датчике (sensor_stale), не давая «слепых» советов.
            if has_weather and month in ACTIVE_MONTHS and metrics["tmax_24h"] is not None:
                tmax = float(metrics["tmax_24h"])
                if tmax >= 22 and metrics["precip_next_7d"] < 3.0:
                    add("dry_period", 3, "watering",
                        f"Сухо и тепло: проверьте влажность почвы в зоне «{zname}»",
                        f"За ближайшие 7 дней осадков почти не ожидается ({metrics['precip_next_7d']:.1f} мм), "
                        f"воздух прогреется до {fmt_c(tmax)}. Без датчика влажности ориентируйтесь на почву: "
                        "если верхние 3–5 см сухие, пора поливать.",
                        f"Прогноз осадков на 7 дней: {metrics['precip_next_7d']:.1f} мм; максимум температуры: {fmt_c(tmax)}.",
                        ["Проверьте почву на глубине 5–10 см",
                         f"Полейте утром или вечером — ориентир {liters} л/м²",
                         "Замульчируйте посадки, чтобы сократить испарение влаги"],
                        plant_ids=z_plant_ids, plant_names=z_plant_names,
                        zone_id=zid, zone_name=zname, time_window=MORNING_OR_EVENING)

    # --- 4. Профилактика грибных болезней (P2/P3) ---
    if has_weather and profiles and month in ACTIVE_MONTHS:
        humid_risk = metrics["rain_soon"] or metrics["rh_max_24h"] >= 85 or metrics["precip_24h"] >= 3.0
        if humid_risk:
            since_treatment = now - timedelta(days=10)
            high: list[dict] = []
            medium: list[dict] = []
            for prof in profiles:
                if _care_has(care_log, {"treatment"}, since_treatment, str(prof["id"])):
                    continue
                risk = prof.get("disease_risk", "medium")
                if risk == "high":
                    high.append(prof)
                elif risk == "medium":
                    medium.append(prof)
            affected = high + medium
            if affected:
                window = metrics["spray_window"]
                risk_text = f"Ожидается влажная погода: осадки до {metrics['rain_h']:.1f} мм, вероятность {metrics['rain_prob_h']:.0f}%, влажность воздуха до {metrics['rh_max_24h']:.0f}%."
                examples = []
                for prof in affected[:4]:
                    diseases = prof.get("diseases") or []
                    if diseases:
                        examples.append(f"{prof.get('name')} — {', '.join(str(d.get('name')) for d in diseases[:2])}")
                ex_text = (" Чаще страдают: " + "; ".join(examples) + ".") if examples else ""
                ids = [str(p["id"]) for p in affected]
                names = [str(p.get("name", p["id"])) for p in affected]
                if window is not None:
                    add("fungal_prevention", 2 if high else 3, "disease",
                        "Влажно и тепло: профилактика грибных болезней",
                        risk_text + ex_text +
                        " Проведите профилактическую обработку в сухое безветренное окно; уже обработанные за последние 10 дней культуры не трогайте.",
                        risk_text + f" Подходящее окно для обработки: {window['label']}.",
                        ["В сухое окно обработайте профилактически: 1 % бордоская смесь или биопрепарат (Фитоспорин-М, Триходерма) — по инструкции производителя",
                         "Для культур с высоким риском используйте зарегистрированный фунгицид строго по инструкции и соблюдайте срок ожидания до сбора урожая",
                         "После дождя осмотрите листья и удалите поражённые — их нельзя оставлять в компост",
                         "Проветривайте теплицу и не допускайте загущения посадок"],
                        plant_ids=ids, plant_names=names,
                        time_window=window["label"], done_kind="treatment")
                else:
                    add("fungal_prevention_weather", 3, "disease",
                        "Влажно: риск грибных болезней — осмотрите растения",
                        risk_text + ex_text +
                        f" Опрыскивание сейчас нежелательно: {metrics['spray_block_reason']}. "
                        "Пока установите сухую погоду, проветрите теплицу, уберите поражённые листья и порыхлите почву.",
                        risk_text + f" Окно обработки: {metrics['spray_block_reason']}.",
                        ["Осмотрите листья и молодые побеги на пятна и налёт",
                         "Удалите и уничтожьте поражённые части растений",
                         "Проветрите теплицу, сократите полив по листьям",
                         "Обработайте фунгицидом, когда стихнет ветер и не будет дождя"],
                        plant_ids=ids, plant_names=names,
                        time_window=None, done_kind=None)

    # --- 5. Осмотр на вредителей (P4) ---
    if has_weather and profiles and month in ACTIVE_MONTHS and metrics["tmax_24h"] is not None:
        if float(metrics["tmax_24h"]) >= 15 and not _care_has(care_log, {"treatment"}, now - timedelta(days=7)):
            pest_plants = [p for p in profiles if p.get("pests")]
            if pest_plants:
                top_pests: list[str] = []
                for prof in pest_plants:
                    for pest in (prof.get("pests") or [])[:2]:
                        name = str(pest.get("name", "")).lower()
                        if name and name not in top_pests:
                            top_pests.append(name)
                        if len(top_pests) >= 5:
                            break
                    if len(top_pests) >= 5:
                        break
                add("pest_monitor", 4, "pest",
                    "Осмотрите растения на вредителей",
                    f"Тепло ({fmt_c(metrics['tmax_24h'])}) — вредители активны. Чаще всего встречаются: {', '.join(top_pests)}. "
                    "Осмотрите нижнюю сторону листьев, молодые побеги и бутоны; при обнаружении обработайте по карточке культуры.",
                    f"Максимум температуры: {fmt_c(metrics['tmax_24h'])}; вредители активны при температуре выше +15 °C.",
                    ["Осмотрите 5–10 растений в разных зонах сада",
                     "Переверните листья и проверьте пазухи побегов и бутоны",
                     "При первых вредителях обработайте вечером в безветренную погоду (фитоверм, битоксибациллин, мыльный раствор — по инструкции)",
                     "Не опрыскивайте инсектицидами цветущие растения днём — это губит пчёл"],
                    plant_ids=[str(p["id"]) for p in pest_plants[:10]],
                    plant_names=[str(p.get("name", p["id"])) for p in pest_plants[:10]],
                    time_window="Сегодня")

    # --- 6. Подкормка (P3) ---
    if profiles and month in ACTIVE_MONTHS:
        if not (has_weather and metrics["tmax_24h"] is not None and float(metrics["tmax_24h"]) >= 32):
            since_feed = now - timedelta(days=14)
            for prof in profiles:
                pid = str(prof["id"])
                if _care_has(care_log, {"feeding"}, since_feed, pid):
                    continue
                ferts = (prof.get("care") or {}).get("fertilizing") or []
                for fert in ferts:
                    if month not in (fert.get("months") or []):
                        continue
                    what = str(fert.get("what", "")).strip()
                    why = str(fert.get("why", "")).strip()
                    detail = what + (f" Зачем: {why}." if why else "")
                    extra = ""
                    if has_weather and metrics["rain_soon"]:
                        extra = " Ожидается дождь: сухие гранулы внесите под рыхление или отложите на сухую погоду, жидкую подкормку — после дождя."
                    add("feeding", 3, "feeding",
                        f"Подкормка: {prof.get('name', pid)}",
                        detail + extra,
                        f"Календарь подкормок культуры: {MONTHS_NOM[month]}. Последние 14 дней подкормка не отмечалась.",
                        ["Вносите удобрение по инструкции производителя, соблюдая дозу и сроки",
                         "Вносите во влажную почву или полейте после внесения сухих гранул",
                         "Не превышайте дозу: избыток азота усиливает рост листьев в ущерб плодоношению и цветению"],
                        plant_ids=[pid], plant_names=[str(prof.get("name", pid))],
                        time_window=MORNING_OR_EVENING, done_kind="feeding")
                    feeding_cards_for.add(pid)
                    break

    # --- 7. Обрезка (P3) ---
    if profiles:
        since_prune = now - timedelta(days=30)
        weather_ok = True
        if has_weather:
            weather_ok = not (
                (metrics["tmin_24h"] is not None and float(metrics["tmin_24h"]) < -5)
                or metrics["current_precip"] > 0.2
            )
        if weather_ok:
            for prof in profiles:
                pid = str(prof["id"])
                pruning = ((prof.get("care") or {}).get("pruning") or {})
                months = pruning.get("when_months") or []
                how = str(pruning.get("how", "")).strip()
                if month not in months or not how:
                    continue
                if _care_has(care_log, {"pruning"}, since_prune, pid):
                    continue
                add("pruning", 3, "pruning",
                    f"Обрезка: {prof.get('name', pid)}",
                    how,
                    f"Календарь культуры: обрезка в {', '.join(MONTHS_NOM[m] for m in months if 1 <= int(m) <= 12)}; за последние 30 дней обрезка не отмечалась.",
                    ["Используйте острый продезинфицированный инструмент (спирт или хлоргексидин после каждого растения)",
                     "Срезы толще 2 см замажьте садовым варом",
                     "Не обрезайте в сильный мороз и под дождём"],
                    plant_ids=[pid], plant_names=[str(prof.get("name", pid))],
                    time_window="В сухой день до 18:00", done_kind="pruning")
                pruning_cards_for.add(pid)

    # --- 8. Сезонные работы из календаря культур (P4) ---
    for prof in profiles:
        pid = str(prof["id"])
        tasks: list[str] = []
        for block in prof.get("seasonal") or []:
            if month in (block.get("months") or []):
                for task in block.get("tasks") or []:
                    text = str(task).strip()
                    if not text or text in tasks:
                        continue
                    low = text.lower()
                    if pid in feeding_cards_for and "подкорм" in low:
                        continue
                    if pid in pruning_cards_for and "обрез" in low:
                        continue
                    tasks.append(text)
        if not tasks:
            continue
        tasks = tasks[:4]
        add("seasonal", 4, "seasonal",
            f"Сезонные работы: {prof.get('name', pid)} ({MONTHS_NOM[month]})",
            f"Календарь культуры на {MONTHS_NOM[month]}: {len(tasks)} {_russian_plural(len(tasks), 'задача', 'задачи', 'задач')}. Отмечайте выполненное в журнале ухода, чтобы не делать работу дважды.",
            f"Календарь ухода культуры на {MONTHS_NOM[month]}.",
            tasks,
            plant_ids=[pid], plant_names=[str(prof.get("name", pid))],
            time_window=None)

    # --- сортировка и идентификаторы ---
    cards.sort(key=lambda c: (c["priority"], CATEGORY_ORDER.get(c["category"], 99), c["title"]))
    for idx, c in enumerate(cards):
        suffix = "-".join(c["plants"][:3]) or (f"zone{c['zone_id']}" if c["zone_id"] is not None else "all")
        c["id"] = f"{c['rule']}:{suffix}:{idx}"
    return cards


def summarize(cards: list[dict[str, Any]]) -> dict[str, Any]:
    counts = {str(p): 0 for p in (1, 2, 3, 4)}
    for c in cards:
        counts[str(c["priority"])] = counts.get(str(c["priority"]), 0) + 1
    return {
        "total": len(cards),
        "by_priority": counts,
        "most_important": cards[0]["title"] if cards else None,
    }
