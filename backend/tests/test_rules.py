"""Юнит-тесты рекомендательного движка (без сети и БД)."""
from __future__ import annotations

from datetime import datetime, timedelta, timezone

from app.rules import (
    build_recommendations, compute_metrics, in_watering_window, next_watering_window_label, summarize,
)
from tests.helpers import (
    EVENING_NOW, SUMMER_NOW, care_entry, garden_plant, make_weather, plant_profile, rule_cards, zone_input,
)

TZ = "Europe/Moscow"


def cards_for(library, ids=("apple", "tomato"), *, zones=None, weather=None, care_log=None, now=SUMMER_NOW,
              cfg=None, location_set=True, profile_overrides=None):
    profiles = [plant_profile(library, pid, **(profile_overrides or {}).get(pid, {})) for pid in ids]
    plants = [garden_plant(p, instance_id=i + 1, zone_id=1, zone_name="Зона 1") for i, p in enumerate(profiles)]
    if zones is None:
        zones = [zone_input(moisture=50.0)]
    return build_recommendations(
        plants=plants, zones=zones, weather=weather, now=now, tz_name=TZ,
        care_log=care_log or [], cfg=cfg or {}, location_set=location_set,
    )


# ---------- метрики и окна ----------

def test_compute_metrics_basic(summer_weather):
    m = compute_metrics(summer_weather, SUMMER_NOW.astimezone(__import__("zoneinfo").ZoneInfo(TZ)))
    assert m["tmin_24h"] == 15.0
    assert m["tmax_24h"] == 26.0
    assert m["precip_12h"] == 0.0
    assert m["rain_soon"] is False
    assert m["spray_window"] is not None
    assert m["spray_window"]["label"] == "Сегодня 18:00–22:00"


def test_compute_metrics_rain_soon():
    w = make_weather(SUMMER_NOW, hour_overrides={k: {"precip": 1.0, "precip_prob": 75.0} for k in range(6, 12)})
    m = compute_metrics(w, SUMMER_NOW.astimezone(__import__("zoneinfo").ZoneInfo(TZ)))
    assert m["precip_12h"] == 6.0
    assert m["prob_12h"] == 75.0
    assert m["rain_soon"] is True


def test_spray_window_moves_to_tomorrow_when_evening_windy():
    w = make_weather(SUMMER_NOW, hour_overrides={k: {"wind_speed": 8.0} for k in range(12, 17)})
    m = compute_metrics(w, SUMMER_NOW.astimezone(__import__("zoneinfo").ZoneInfo(TZ)))
    assert m["spray_window"] is not None
    assert m["spray_window"]["label"] == "Завтра 18:00–22:00"


def test_spray_window_none_when_both_evenings_bad():
    overrides = {k: {"wind_speed": 8.0} for k in list(range(12, 17)) + list(range(36, 41))}
    w = make_weather(SUMMER_NOW, hour_overrides=overrides)
    m = compute_metrics(w, SUMMER_NOW.astimezone(__import__("zoneinfo").ZoneInfo(TZ)))
    assert m["spray_window"] is None
    assert "ветер" in m["spray_block_reason"]


def test_spray_window_blocked_by_night_rain():
    overrides = {k: {"precip": 1.2, "precip_prob": 70.0} for k in (16, 17, 18, 19)}
    w = make_weather(SUMMER_NOW, hour_overrides=overrides)
    m = compute_metrics(w, SUMMER_NOW.astimezone(__import__("zoneinfo").ZoneInfo(TZ)))
    assert m["spray_window"]["label"] == "Завтра 18:00–22:00"
    assert compute_metrics(make_weather(SUMMER_NOW, hour_overrides={**overrides, **{k: {"precip": 1.2, "precip_prob": 70.0} for k in (40, 41, 42, 43)}}), SUMMER_NOW.astimezone(__import__("zoneinfo").ZoneInfo(TZ)))["spray_window"] is None


def test_spray_window_blocked_by_cold_and_rain():
    w = make_weather(SUMMER_NOW, hour_overrides={**{k: {"temperature_2m": 4.0} for k in range(12, 17)},
                                                 **{k: {"temperature_2m": 4.0} for k in range(36, 41)}})
    m = compute_metrics(w, SUMMER_NOW.astimezone(__import__("zoneinfo").ZoneInfo(TZ)))
    assert m["spray_window"] is None
    assert "температура" in m["spray_block_reason"]

    w2 = make_weather(SUMMER_NOW, hour_overrides={**{k: {"precip": 1.0, "precip_prob": 80.0} for k in range(12, 17)},
                                                   **{k: {"precip": 1.0, "precip_prob": 80.0} for k in range(36, 41)}})
    m2 = compute_metrics(w2, SUMMER_NOW.astimezone(__import__("zoneinfo").ZoneInfo(TZ)))
    assert m2["spray_window"] is None
    assert "дождь" in m2["spray_block_reason"] or "вероятность" in m2["spray_block_reason"]


def test_watering_window_helpers():
    zone = {"window1_start": "06:00", "window1_end": "09:00", "window2_start": "18:00", "window2_end": "21:00"}
    tz = __import__("zoneinfo").ZoneInfo(TZ)

    def local(h, m=0, day=15):
        return datetime(2026, 6, day, h, m, tzinfo=tz)

    assert in_watering_window(local(6, 30), zone) is True
    assert in_watering_window(local(12, 0), zone) is False
    assert in_watering_window(local(21, 0), zone) is False
    assert next_watering_window_label(local(6, 30), zone) == "сейчас (до 09:00)"
    assert next_watering_window_label(local(12, 0), zone) == "сегодня 18:00–21:00"
    assert next_watering_window_label(local(22, 0), zone) == "завтра 06:00–09:00"
    midnight_zone = {"window1_start": "22:00", "window1_end": "02:00", "window2_start": "06:00", "window2_end": "07:00"}
    assert in_watering_window(local(23, 0), midnight_zone) is True
    assert in_watering_window(local(1, 0), midnight_zone) is True
    assert in_watering_window(local(3, 0), midnight_zone) is False


# ---------- заморозки ----------

def test_frost_rule_affects_only_sensitive_plants(library):
    overrides = {k: {"temperature_2m": -2.0} for k in range(16, 27)}  # ночь на 16 июня
    weather = make_weather(SUMMER_NOW, hour_overrides=overrides)
    cards = cards_for(library, ids=("apple", "tomato", "rose", "apricot"), weather=weather)
    frost = rule_cards(cards, "frost")
    assert len(frost) == 1
    card = frost[0]
    assert card["priority"] == 1
    assert card["category"] == "frost"
    assert card["done_kind"] == "cover"
    assert set(card["plants"]) == {"tomato", "rose", "apricot"}  # яблоня переносит -4 °C
    assert "apple" not in card["plants"]
    assert "−2 °C" in card["title"]
    assert any("укройте" in a.lower() for a in card["actions"])
    assert cards[0]["rule"] == "frost"  # самая важная карточка первой


def test_no_frost_when_warm(library, summer_weather):
    cards = cards_for(library, ids=("apple", "tomato", "rose"), weather=summer_weather)
    assert rule_cards(cards, "frost") == []


def test_no_frost_rule_in_winter(library):
    now = datetime(2026, 12, 15, 6, 0, tzinfo=timezone.utc)
    weather = make_weather(now, tmin=-15, tmax=-8)
    cards = cards_for(library, ids=("apple", "tomato", "rose"), weather=weather, now=now)
    assert rule_cards(cards, "frost") == []


# ---------- жара ----------

def test_heat_rule_selects_sensitive_plants(library):
    weather = make_weather(SUMMER_NOW, tmin=20, tmax=33)
    overrides = {"tomato": {"heat_sensitive_above_c": 30}, "apple": {"heat_sensitive_above_c": 35},
                 "hydrangea": {"heat_sensitive_above_c": 26}}
    cards = cards_for(library, ids=("tomato", "apple", "hydrangea"), weather=weather, profile_overrides=overrides)
    heat = rule_cards(cards, "heat")
    assert len(heat) == 1
    card = heat[0]
    assert card["priority"] == 2
    assert set(card["plants"]) == {"tomato", "hydrangea"}
    assert "apple" not in card["plants"]
    assert "+33 °C" in card["title"]
    assert any("Не подкармливайте" in a for a in card["actions"])


# ---------- полив ----------

def test_watering_need_card(library, summer_weather):
    cards = cards_for(library, zones=[zone_input(moisture=22.0, age_min=5.0)], weather=summer_weather)
    watering = rule_cards(cards, "watering_need")
    assert len(watering) == 1
    card = watering[0]
    assert card["priority"] == 1
    assert "Зона 1" in card["title"] and "22%" in card["title"]
    assert "Автополив включён" in card["detail"]
    assert "сейчас (до 09:00)" == card["time_window"]
    assert card["done_kind"] is None


def test_watering_manual_when_auto_off_or_paused(library, summer_weather):
    cards = cards_for(library, ids=("apple",), zones=[zone_input(moisture=22.0, auto_enabled=False)], weather=summer_weather)
    assert "выключен" in rule_cards(cards, "watering_need")[0]["detail"]
    cards2 = cards_for(library, ids=("apple",), zones=[zone_input(moisture=22.0)], weather=summer_weather,
                       cfg={"enabled": False})
    assert "на паузе" in rule_cards(cards2, "watering_need")[0]["detail"]


def test_watering_next_window_afternoon(library, summer_weather):
    now = datetime(2026, 6, 15, 9, 0, tzinfo=timezone.utc)  # 12:00 МСК
    weather = make_weather(now, tmin=16, tmax=27)
    cards = cards_for(library, ids=("apple",), zones=[zone_input(moisture=22.0)], weather=weather, now=now)
    card = rule_cards(cards, "watering_need")[0]
    assert card["time_window"] == "сегодня 18:00–21:00"


def test_rain_skips_watering_but_not_very_dry_soil(library):
    weather = make_weather(SUMMER_NOW, hour_overrides={k: {"precip": 1.5, "precip_prob": 85.0} for k in range(6, 12)})
    cards = cards_for(library, zones=[zone_input(moisture=26.0)], weather=weather)
    assert rule_cards(cards, "watering_need") == []
    rain_cards = rule_cards(cards, "rain_skip_watering")
    assert len(rain_cards) == 1
    assert rain_cards[0]["priority"] == 4
    assert "9.0 мм" in rain_cards[0]["detail"]

    cards_very_dry = cards_for(library, zones=[zone_input(moisture=10.0)], weather=weather)
    assert len(rule_cards(cards_very_dry, "watering_need")) == 1
    assert rule_cards(cards_very_dry, "rain_skip_watering") == []


def test_watering_card_hidden_while_watering_now(library, summer_weather):
    cards = cards_for(library, zones=[zone_input(moisture=22.0, watering_now=True)], weather=summer_weather)
    assert rule_cards(cards, "watering_need") == []
    assert rule_cards(cards, "rain_skip_watering") == []
    # без флага карточка на месте
    cards2 = cards_for(library, zones=[zone_input(moisture=22.0)], weather=summer_weather)
    assert len(rule_cards(cards2, "watering_need")) == 1


def test_overwater_card(library, summer_weather):
    cards = cards_for(library, zones=[zone_input(moisture=86.0)], weather=summer_weather)
    over = rule_cards(cards, "overwater")
    assert len(over) == 1
    assert over[0]["priority"] == 2
    assert rule_cards(cards, "watering_need") == []


def test_sensor_stale_card(library, summer_weather):
    cards = cards_for(library, zones=[zone_input(moisture=20.0, age_min=120.0)], weather=summer_weather)
    assert len(rule_cards(cards, "sensor_stale")) == 1
    assert rule_cards(cards, "watering_need") == []
    assert rule_cards(cards, "dry_period") == []
    assert rule_cards(cards, "overwater") == []


def test_dry_period_forecast_without_sensor(library):
    weather = make_weather(SUMMER_NOW, tmin=17, tmax=28)
    cards = cards_for(library, zones=[zone_input(moisture=None, age_min=None)], weather=weather)
    dry = rule_cards(cards, "dry_period")
    assert len(dry) == 1
    assert dry[0]["priority"] == 3
    assert "0.0 мм" in dry[0]["detail"]

    rainy = make_weather(SUMMER_NOW, tmin=17, tmax=28,
                         hour_overrides={k: {"precip": 1.0, "precip_prob": 70.0} for k in range(6, 12)})
    cards2 = cards_for(library, zones=[zone_input(moisture=None, age_min=None)], weather=rainy)
    assert rule_cards(cards2, "dry_period") == []


def test_cool_weather_does_not_trigger_dry_period(library):
    weather = make_weather(SUMMER_NOW, tmin=10, tmax=18)
    cards = cards_for(library, zones=[zone_input(moisture=None, age_min=None)], weather=weather)
    assert rule_cards(cards, "dry_period") == []


# ---------- болезни и вредители ----------

def test_fungal_prevention_with_spray_window(library):
    weather = make_weather(SUMMER_NOW, hour_overrides={k: {"humidity": 92.0} for k in range(0, 25)})
    overrides = {"tomato": {"disease_risk": "high"}, "apple": {"disease_risk": "high"}}
    cards = cards_for(library, ids=("tomato", "apple"), weather=weather, profile_overrides=overrides)
    fungal = rule_cards(cards, "fungal_prevention")
    assert len(fungal) == 1
    card = fungal[0]
    assert card["priority"] == 2
    assert card["done_kind"] == "treatment"
    assert card["time_window"] == "Сегодня 18:00–22:00"
    assert set(card["plants"]) == {"tomato", "apple"}
    assert "Парша" in card["detail"] or "Фитофтороз" in card["detail"]
    assert any("по инструкции" in a.lower() for a in card["actions"])


def test_fungal_prevention_respects_recent_treatment(library):
    weather = make_weather(SUMMER_NOW, hour_overrides={k: {"humidity": 92.0} for k in range(0, 25)})
    overrides = {"tomato": {"disease_risk": "high"}, "apple": {"disease_risk": "high"}}
    log = [care_entry("treatment", plant_id="tomato", days_ago=2, now=SUMMER_NOW)]
    cards = cards_for(library, ids=("tomato", "apple"), weather=weather, care_log=log, profile_overrides=overrides)
    fungal = rule_cards(cards, "fungal_prevention")
    assert len(fungal) == 1
    assert fungal[0]["plants"] == ["apple"]
    log2 = log + [care_entry("treatment", plant_id="apple", days_ago=3, now=SUMMER_NOW)]
    cards2 = cards_for(library, ids=("tomato", "apple"), weather=weather, care_log=log2, profile_overrides=overrides)
    assert rule_cards(cards2, "fungal_prevention") == []
    # старая обработка (11 дней назад) не подавляет рекомендацию
    log_old = [care_entry("treatment", plant_id="tomato", days_ago=11, now=SUMMER_NOW),
               care_entry("treatment", plant_id="apple", days_ago=11, now=SUMMER_NOW)]
    cards3 = cards_for(library, ids=("tomato", "apple"), weather=weather, care_log=log_old, profile_overrides=overrides)
    assert len(rule_cards(cards3, "fungal_prevention")) == 1


def test_fungal_prevention_medium_risk_priority(library):
    weather = make_weather(SUMMER_NOW, hour_overrides={k: {"humidity": 92.0} for k in range(0, 25)})
    cards = cards_for(library, ids=("tomato",), weather=weather, profile_overrides={"tomato": {"disease_risk": "medium"}})
    fungal = rule_cards(cards, "fungal_prevention")
    assert len(fungal) == 1 and fungal[0]["priority"] == 3


def test_fungal_prevention_without_spray_window(library):
    overrides = {k: {"humidity": 92.0} for k in range(0, 25)}
    overrides.update({k: {"wind_speed": 8.0} for k in list(range(12, 17)) + list(range(36, 41))})
    weather = make_weather(SUMMER_NOW, hour_overrides=overrides)
    cards = cards_for(library, ids=("tomato", "apple"), weather=weather,
                      profile_overrides={"tomato": {"disease_risk": "high"}, "apple": {"disease_risk": "high"}})
    assert rule_cards(cards, "fungal_prevention") == []
    fallback = rule_cards(cards, "fungal_prevention_weather")
    assert len(fallback) == 1
    assert fallback[0]["priority"] == 3
    assert fallback[0]["done_kind"] is None
    assert "ветер" in fallback[0]["detail"]


def test_no_fungal_card_when_dry(library, summer_weather):
    cards = cards_for(library, ids=("tomato", "apple"), weather=summer_weather,
                      profile_overrides={"tomato": {"disease_risk": "high"}, "apple": {"disease_risk": "high"}})
    assert rule_cards(cards, "fungal_prevention") == []
    assert rule_cards(cards, "fungal_prevention_weather") == []


def test_pest_monitor_card(library, summer_weather):
    cards = cards_for(library, ids=("apple", "tomato"), weather=summer_weather)
    pest = rule_cards(cards, "pest_monitor")
    assert len(pest) == 1
    assert pest[0]["priority"] == 4
    assert len(pest[0]["plants"]) == 2
    detail = pest[0]["detail"].lower()
    assert "осмотрите" in detail and "вредители активны" in detail
    assert any(word in detail for word in ("тл", "клещ", "плодожор", "мучнист", "жук", "слиз", "белокрыл"))


def test_pest_monitor_suppressed_after_treatment_and_in_cold(library, summer_weather):
    log = [care_entry("treatment", plant_id="apple", days_ago=2, now=SUMMER_NOW)]
    cards = cards_for(library, ids=("apple", "tomato"), weather=summer_weather, care_log=log)
    assert rule_cards(cards, "pest_monitor") == []
    cold = make_weather(SUMMER_NOW, tmin=4, tmax=11)
    cards_cold = cards_for(library, ids=("apple", "tomato"), weather=cold)
    assert rule_cards(cards_cold, "pest_monitor") == []


# ---------- подкормка и обрезка ----------

def _with_fertilizer_months(library, pid, months):
    prof = plant_profile(library, pid)
    prof["care"] = dict(prof["care"])
    prof["care"]["fertilizing"] = [{"months": months, "what": "Комплексное удобрение 20 г/м²", "why": "рост и развитие"}]
    prof["seasonal"] = [{"months": months, "tasks": ["Подкормите растения комплексным удобрением", "Проверьте влажность почвы", "Удалите сорняки"]}]
    return prof


def test_feeding_rule(library, summer_weather):
    prof = _with_fertilizer_months(library, "apple", [6])
    plants = [garden_plant(prof, zone_id=1)]
    cards = build_recommendations(plants=plants, zones=[zone_input(moisture=50.0)], weather=summer_weather,
                                  now=SUMMER_NOW, tz_name=TZ)
    feed = rule_cards(cards, "feeding")
    assert len(feed) == 1
    assert feed[0]["priority"] == 3 and feed[0]["done_kind"] == "feeding"
    assert "Комплексное удобрение 20 г/м²" in feed[0]["detail"]
    assert "Ожидается дождь" not in feed[0]["detail"]
    # сезонная задача про подкормку скрыта, т.к. есть персональная карточка подкормки
    seasonal = rule_cards(cards, "seasonal")
    assert len(seasonal) == 1
    assert not any("подкорм" in t.lower() for t in seasonal[0]["actions"])
    assert len(seasonal[0]["actions"]) == 2


def test_feeding_rain_note_and_suppression(library):
    prof = _with_fertilizer_months(library, "apple", [6])
    rain = make_weather(SUMMER_NOW, hour_overrides={k: {"precip": 1.5, "precip_prob": 80.0} for k in range(6, 12)})
    cards = build_recommendations(plants=[garden_plant(prof)], zones=[zone_input(moisture=50.0)], weather=rain,
                                  now=SUMMER_NOW, tz_name=TZ)
    assert "Ожидается дождь" in rule_cards(cards, "feeding")[0]["detail"]

    log = [care_entry("feeding", plant_id="apple", days_ago=3, now=SUMMER_NOW)]
    cards2 = build_recommendations(plants=[garden_plant(prof)], zones=[zone_input(moisture=50.0)], weather=rain,
                                   now=SUMMER_NOW, tz_name=TZ, care_log=log)
    assert rule_cards(cards2, "feeding") == []
    # сезонные задачи остались, включая подкормку
    assert len(rule_cards(cards2, "seasonal")) == 1

    hot = make_weather(SUMMER_NOW, tmin=22, tmax=34)
    cards3 = build_recommendations(plants=[garden_plant(prof)], zones=[zone_input(moisture=50.0)], weather=hot,
                                   now=SUMMER_NOW, tz_name=TZ)
    assert rule_cards(cards3, "feeding") == []


def test_pruning_rule_and_weather_guards(library, summer_weather):
    prof = plant_profile(library, "apple")
    prof["care"] = dict(prof["care"])
    prof["care"]["pruning"] = {"when_months": [6], "how": "Укоротите однолетние приросты на треть, удалите сухие ветви."}
    plants = [garden_plant(prof)]

    cards = build_recommendations(plants=plants, zones=[zone_input(moisture=50.0)], weather=summer_weather,
                                  now=SUMMER_NOW, tz_name=TZ)
    prune = rule_cards(cards, "pruning")
    assert len(prune) == 1
    assert prune[0]["done_kind"] == "pruning" and prune[0]["priority"] == 3
    assert "Укоротите" in prune[0]["detail"]

    log = [care_entry("pruning", plant_id="apple", days_ago=5, now=SUMMER_NOW)]
    cards2 = build_recommendations(plants=plants, zones=[zone_input(moisture=50.0)], weather=summer_weather,
                                   now=SUMMER_NOW, tz_name=TZ, care_log=log)
    assert rule_cards(cards2, "pruning") == []

    frosty = make_weather(SUMMER_NOW, hour_overrides={k: {"temperature_2m": -8.0} for k in range(14, 24)})
    cards3 = build_recommendations(plants=plants, zones=[zone_input(moisture=50.0)], weather=frosty,
                                   now=SUMMER_NOW, tz_name=TZ)
    assert rule_cards(cards3, "pruning") == []

    wet = make_weather(SUMMER_NOW, current={"precipitation": 1.0})
    cards4 = build_recommendations(plants=plants, zones=[zone_input(moisture=50.0)], weather=wet,
                                   now=SUMMER_NOW, tz_name=TZ)
    assert rule_cards(cards4, "pruning") == []

    # в другой месяц обрезка не предлагается
    prof["care"]["pruning"]["when_months"] = [3, 4]
    cards5 = build_recommendations(plants=[garden_plant(prof)], zones=[zone_input(moisture=50.0)],
                                   weather=summer_weather, now=SUMMER_NOW, tz_name=TZ)
    assert rule_cards(cards5, "pruning") == []


# ---------- сезонные работы и служебные карточки ----------

def test_seasonal_tasks_for_current_month(library, summer_weather):
    prof = plant_profile(library, "apple")
    prof["seasonal"] = [{"months": [6, 7], "tasks": ["Задача июня один", "Задача июня два"]},
                        {"months": [9], "tasks": ["Сентябрьская задача"]}]
    cards = build_recommendations(plants=[garden_plant(prof)], zones=[zone_input(moisture=50.0)],
                                  weather=summer_weather, now=SUMMER_NOW, tz_name=TZ)
    seasonal = rule_cards(cards, "seasonal")
    assert len(seasonal) == 1
    assert seasonal[0]["actions"] == ["Задача июня один", "Задача июня два"]
    assert "июнь" in seasonal[0]["title"]


def test_empty_garden_and_missing_location(library, summer_weather):
    cards = build_recommendations(plants=[], zones=[], weather=summer_weather, now=SUMMER_NOW, tz_name=TZ)
    assert len(rule_cards(cards, "garden_empty")) == 1
    cards2 = build_recommendations(plants=[garden_plant(plant_profile(library, "apple"))], zones=[zone_input()],
                                   weather=None, now=SUMMER_NOW, tz_name=TZ, location_set=False,
                                   weather_error="нет связи")
    assert len(rule_cards(cards2, "setup_location")) == 1
    assert rule_cards(cards2, "weather_unavailable") == []
    cards3 = build_recommendations(plants=[garden_plant(plant_profile(library, "apple"))], zones=[zone_input()],
                                   weather=None, now=SUMMER_NOW, tz_name=TZ, weather_error="нет связи")
    unavailable = rule_cards(cards3, "weather_unavailable")
    assert len(unavailable) == 1 and unavailable[0]["priority"] == 2
    assert "нет связи" in unavailable[0]["detail"]
    assert rule_cards(cards3, "watering_need")  # полив по датчику работает и без погоды


def test_stale_weather_warning(library, summer_weather):
    stale = dict(summer_weather)
    stale["fetched_at"] = (SUMMER_NOW - timedelta(hours=3)).isoformat()
    stale["expires_at"] = (SUMMER_NOW - timedelta(hours=2)).isoformat()
    cards = cards_for(library, ids=("apple",), weather=stale, profile_overrides={"apple": {"disease_risk": "high"}})
    warn = rule_cards(cards, "weather_stale")
    assert len(warn) == 1 and warn[0]["priority"] == 4
    assert "устарел" in warn[0]["title"]


def test_summarize_counts(library, summer_weather):
    cards = cards_for(library, zones=[zone_input(moisture=22.0)], weather=summer_weather)
    s = summarize(cards)
    assert s["total"] == len(cards)
    assert sum(s["by_priority"].values()) == len(cards)
    assert s["most_important"] == cards[0]["title"]
    assert s["by_priority"]["1"] >= 1
