# API «Садка»

Интерактивная документация OpenAPI: `http://<сервер>:8000/docs`. Ниже — сводка для интеграций и отладки.

Базовый URL: `http://<сервер>:8000`. Время — ISO-8601 UTC (`2026-06-15T03:30:00+00:00`).

Публичные маршруты без авторизации: `GET /health` (`{ok, version, time}`), `/` (PWA), `/docs`, `/openapi.json`, `/manifest.webmanifest`, `/sw.js`, `/static/*`.

## Авторизация

- **Владелец** (`/api/v1/*`): если пароль не установлен, доступ открыт. Если установлен — cookie `sadik_session` (HttpOnly, SameSite=Lax, 30 дней) + для `POST/PUT/PATCH/DELETE` заголовок `X-CSRF-Token` (значение `csrf` из `/api/auth/status`, `/api/auth/login`, `/api/auth/setup`).
- **Контроллер** (`/api/device/*`): заголовок `Authorization: Bearer sdk_…` с токеном устройства. Токен выдаётся один раз при создании/перевыпуске и хранится на сервере только как SHA-256-хэш. Устройство имеет доступ только к своим телеметрии и командам.

| Метод | Путь | Назначение |
|---|---|---|
| GET | `/api/auth/status` | `{password_set, authenticated, csrf}` |
| POST | `/api/auth/setup` | `{password}` — установить пароль, если его ещё нет (409, если уже установлен) |
| POST | `/api/auth/login` | `{password}` → cookie + `{ok, csrf}`; 5 неудач за 15 минут → 429 |
| POST | `/api/auth/logout` | Выход, сессия удаляется |
| POST | `/api/auth/password` | `{current_password, new_password}`; пустой `new_password` снимает пароль; нужна сессия + CSRF |

## Владелец: `/api/v1`

### Библиотека и сад

| Метод | Путь | Описание |
|---|---|---|
| GET | `/api/v1/health` | `{ok, version, time, scheduler_enabled, last_tick_at, plants_in_library, library_errors}` |
| GET | `/api/v1/library/groups` | 8 групп с количеством растений |
| GET | `/api/v1/library/plants?group=&q=` | Список растений (краткие карточки); `q` — слова через пробел (И-поиск) |
| GET | `/api/v1/library/plants/{id}` | Полный профиль растения + `group_name`, `group_icon` |
| GET | `/api/v1/garden` | Растения сада с краткими карточками |
| POST | `/api/v1/garden` | `{plant_id, zone_id?, nickname?, planted_on?, quantity?, notes?}` → 201 |
| PATCH | `/api/v1/garden/{id}` | Частичное обновление; `clear_zone: true` — отвязать от зоны |
| DELETE | `/api/v1/garden/{id}` | Удалить из сада |
| GET | `/api/v1/zones` | Зоны с последним замером, онлайн-статусом и предварительным решением |
| POST | `/api/v1/zones` | `{name, device_id?, relay_channel, sensor_channel, moisture_min, moisture_target, pulse_sec, max_daily_sec, window1_start, window1_end, window2_start, window2_end, auto_enabled, crop_note}` |
| PATCH | `/api/v1/zones/{id}` | Частичное обновление; `clear_device: true` — отвязать контроллер |
| DELETE | `/api/v1/zones/{id}` | Удалить зону (журнал поливов зоны удаляется, растения остаются без зоны) |

### Погода, рекомендации, журнал

| Метод | Путь | Описание |
|---|---|---|
| GET | `/api/v1/geocode?q=` | Поиск места (Open-Meteo Geocoding), `q` ≥ 2 символов |
| GET | `/api/v1/weather` | Прогноз (кеш 30 минут): `current`, `hourly`, `daily`, `stale`, `source`, `location` |
| POST | `/api/v1/weather/refresh` | Принудительно обновить прогноз (при сбое сети — устаревший кеш с `stale: true`; без кеша — 502) |
| GET | `/api/v1/advice` | `{recommendations, summary, weather, weather_info, location, generated_at, local_time, timezone}` |
| POST | `/api/v1/advice/complete` | `{category, title, plant_ids, zone_id?, product?}` — отметить выполненным (создаёт записи журнала; категории `frost/shelter→cover`, `disease/pest→treatment`, `feeding→feeding`, `pruning→pruning`) |
| GET | `/api/v1/care-log?limit=50` | Журнал ухода |
| POST | `/api/v1/care-log` | `{kind, title, plant_id?, zone_id?, product?, note?, ts?}`; `kind`: `watering, treatment, feeding, pruning, planting, cover, harvest, other` |
| DELETE | `/api/v1/care-log/{id}` | Удалить запись |
| GET | `/api/v1/events?limit=50` | Системные события (контроллеры, автополив, настройки) |

### Устройства и полив

| Метод | Путь | Описание |
|---|---|---|
| GET | `/api/v1/devices` | Контроллеры: `online`, `last_seen_at`, `state`, `zones` |
| POST | `/api/v1/devices` | `{name, kind: "esp32"\|"simulator"}` → `{device, token}` (токен один раз!) |
| POST | `/api/v1/devices/{id}/token` | Перевыпуск токена → `{device, token}` |
| DELETE | `/api/v1/devices/{id}` | Удалить контроллер (зоны отвязываются, показания и команды удаляются) |
| GET | `/api/v1/watering/overview` | Полный обзор: `config`, `zones` (с `decision`, `active_event`, `last_event`, `pending_command`, влажностью и лимитами), `events`, `last_tick` |
| PUT | `/api/v1/watering/config` | Частичное обновление глобальных параметров автоматики |
| POST | `/api/v1/watering/manual` | `{zone_id, duration_sec}` → команда `water_on` (409, если контроллер офлайн/занят) |
| POST | `/api/v1/watering/stop` | `{zone_id}` → команда `water_off`, ожидающие `water_on` зоны отменяются |
| POST | `/api/v1/watering/stop-all` | Команда `stop_all` всем контроллерам |
| POST | `/api/v1/watering/tick` | Внеплановый такт планировщика |
| GET | `/api/v1/watering/events?limit=50` | История поливов |
| GET | `/api/v1/watering/commands?limit=30` | Журнал команд (статусы `pending/sent/done/failed/expired/cancelled`) |
| GET | `/api/v1/settings` | Место, параметры автоматики, `password_set`, версия, время |
| PUT | `/api/v1/settings/location` | `{name, lat, lon, timezone}` |

### Пример: карточка рекомендации

```json
{
  "id": "watering_need:zone1:0",
  "rule": "watering_need",
  "priority": 1,
  "priority_label": "Срочно",
  "category": "watering",
  "category_label": "Полив",
  "title": "Полейте зону «Теплица»: влажность 22%",
  "detail": "Влажность почвы на пороге или ниже: 22% при пороге 35% (цель 60%). Автополив включён: ближайшее окно — сейчас (до 09:00)…",
  "reason": "Датчик влажности (замер 5 мин назад): 22%. Порог для зоны — 35%, цель — 60%.",
  "actions": ["Полейте под корень утром (до 10:00) или вечером (после 18:00)", "…"],
  "plants": ["tomato", "cucumber"], "plant_names": ["Томат", "Огурец"],
  "zone_id": 1, "zone_name": "Теплица",
  "time_window": "сейчас (до 09:00)", "done_kind": null, "date": "2026-06-15"
}
```

## Протокол контроллера: `/api/device`

### 1. Телеметрия — `POST /api/device/telemetry`

```json
{
  "fw": "sadik-esp32/1.0.0",
  "seq": 142,
  "rssi": -61,
  "uptime_sec": 98640,
  "readings": [
    {"ch": 1, "type": "soil_moisture", "value": 22.4},
    {"ch": 2, "type": "soil_moisture", "value": 34.1}
  ],
  "relays": {"1": "off", "2": "off"},
  "faults": []
}
```

- Допустимые `type`: `soil_moisture`, `soil_temp`, `air_temp`, `air_humidity`, `flow_lpm`, `leak`, `tank_level`, `rain`, `battery`. Неизвестные типы и значения вне 0–100 для влажности/уровня/батареи отбрасываются с предупреждением в ответе и записи в журнал (не чаще раза в 10 минут).
- После сохранения сервер сразу выполняет такт планировщика (может создать команду) и закрывает события полива, если реле выключено.
- Ответ: `{"ok": true, "server_time": "…", "ack_seq": 142, "commands_ready": 1, "warnings": null, "poll_after_sec": 2}`. `401` — неверный/отсутствующий токен.

### 2. Получение команд — `GET /api/device/commands`

```json
{
  "commands": [
    {
      "id": "b0c1…",
      "type": "water_on",
      "payload": {"channel": 1, "duration_sec": 90, "zone_id": 1, "reason": "Влажность 22% не выше порога 35% (цель 60%)"},
      "expires_at": "2026-06-15T03:32:00+00:00",
      "created_at": "2026-06-15T03:30:00+00:00"
    }
  ],
  "server_time": "2026-06-15T03:30:05+00:00"
}
```

- `water_on` выдаётся один раз (статус `pending → sent`), имеет `expires_at` (по умолчанию 120 секунд). Просроченные команды переводятся в `expired` и не выдаются.
- `water_off` и `stop_all` не имеют срока и **повторяются при каждом опросе**, пока устройство не подтвердит их (at-least-once; устройство обязано обрабатывать их идемпотентно).
- `dose`/`spray` и иные типы сервер не создаёт; устройство обязано отклонять неизвестные команды.

### 3. Подтверждение — `POST /api/device/commands/{id}/ack`

```json
{"status": "done", "result": {"started": true, "channel": 1, "duration_sec": 90}}
```

- `status`: `done` или `failed` (в `result.error` — причина). Идемпотентно: повторный ACK по завершённой/просроченной команде не меняет состояние (для просроченной вернётся её статус `expired`).
- `done` для `water_on` открывает событие полива (фиксирует `moisture_before`, `started_at`); при `failed` событие не создаётся.
- `done` для `water_off`/`stop_all` закрывает активные события со статусом `stopped`.
- `404` — команда не принадлежит этому устройству.

### Гарантии безопасности

- Все команды `water_on` имеют длительность ≤ `device_max_sec` и срок годности; контроллер дополнительно ограничивает `MAX_PULSE_SEC`, проверяет NTP-время и выключает реле сам.
- Сервер закрывает «зависшие» события и шлёт `water_off`, если телеметрия показывает включённое реле после дедлайна + 15 секунд.
- Устройство должно запускаться с выключенными реле, использовать нормально закрытые клапаны и закрывать всё при длительной потере связи.
