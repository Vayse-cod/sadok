#!/usr/bin/env python3
"""Виртуальный контроллер «Садок» — проверка автополива без железа.

Имитирует ESP32 из firmware/esp32_sadik: отправляет влажность почвы, опрашивает команды,
включает/выключает «реле» и подтверждает выполнение. Влажность растёт, пока «реле» открыто,
и постепенно падает в остальное время.

Пример:
    python scripts/simulate_device.py --token sdk_... --channels 2 --start 24

Режим MQTT (как ESP32 через облачный/локальный брокер, без HTTP-сервера):
    python scripts/simulate_device.py --mqtt --broker 127.0.0.1:1883 --token sdk_...
    python scripts/simulate_device.py --mqtt --broker broker.example.com:8883 --tls --user U --password P --token sdk_...

Токен берётся в приложении: «Полив» → «Контроллеры» → «Добавить» (тип «Симулятор»).
Сервер по умолчанию: http://127.0.0.1:8000 (или переменная SADIK_SERVER).
Токен также можно задать переменной окружения SADOK_DEVICE_TOKEN.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import secrets
import socket
import ssl
import struct
import sys
import time
from collections import deque
from datetime import datetime, timezone

try:
    import httpx
except ImportError:  # pragma: no cover
    print("Не установлен httpx. Выполните: pip install -r requirements.txt")
    sys.exit(1)


def iso_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def parse_iso(value: str | None) -> datetime | None:
    if not value:
        return None
    try:
        dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
        return dt if dt.tzinfo else dt.replace(tzinfo=timezone.utc)
    except ValueError:
        return None


def log(message: str) -> None:
    print(f"[{datetime.now().strftime('%H:%M:%S')}] {message}", flush=True)


# ---------------------------------------------------------------------------
#  MQTT-режим (удалённое управление через брокер; телефон и контроллер — клиенты)
# ---------------------------------------------------------------------------
FW_VERSION = "sadik-simulator/1.0"
MAX_PULSE_SEC = 1800  # как MAX_PULSE_SEC в прошивке ESP32
WILL_PAYLOAD = b'{"online":false}'  # will-сообщение статуса при обрыве связи


def hash16_for_token(token: str) -> str:
    """Первые 16 hex-символов SHA-256(токен UTF-8) — идентификатор устройства в топиках MQTT.

    Сам токен никогда не попадает ни в топики, ни в payload'ы (только этот хеш).
    """
    return hashlib.sha256(token.encode("utf-8")).hexdigest()[:16]


def mqtt_topics(token: str, prefix: str = "sadok/v1") -> dict[str, str]:
    """Топики устройства: sadok/v1/<hash16>/{telemetry,status,ack,cmd}."""
    p = (prefix or "sadok/v1").strip("/")
    base = f"{p}/{hash16_for_token(token)}"
    return {name: f"{base}/{name}" for name in ("telemetry", "status", "ack", "cmd")}


def _enc_varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n % 128
        n //= 128
        if n > 0:
            b |= 0x80
        out.append(b)
        if n == 0:
            return bytes(out)


def _mqtt_str(value: str) -> bytes:
    raw = value.encode("utf-8")
    return struct.pack("!H", len(raw)) + raw


def _mqtt_bytes(raw: bytes) -> bytes:
    return struct.pack("!H", len(raw)) + raw


class MqttError(Exception):
    """Ошибка MQTT-соединения (обрыв, отказ брокера, некорректный пакет)."""


class MiniMqttClient:
    """Минимальный MQTT 3.1.1 клиент (QoS 0, опционально TLS) на стандартной библиотеке.

    Умеет: CONNECT + CONNACK (с will), SUBSCRIBE (ждёт SUBACK), PUBLISH QoS 0,
    приём PUBLISH, PINGREQ. Используется симулятором и тестами.
    """

    def __init__(self, host: str, port: int, client_id: str, username: str = "", password: str = "",
                 tls: bool = False, ca_file: str = "", connect_timeout: float = 5.0, keepalive: int = 30):
        self.host = host
        self.port = int(port)
        self.client_id = client_id
        self.username = username or ""
        self.password = password or ""
        self.tls = bool(tls)
        self.ca_file = ca_file or ""
        self.connect_timeout = connect_timeout
        self.keepalive = int(keepalive)
        self.sock: socket.socket | None = None
        self.connected = False
        self.last_send = 0.0
        self.last_recv = 0.0
        self._buf = bytearray()
        self._pending: deque[tuple[str, bytes]] = deque()
        self._packet_id = 0

    # -- отправка/приём ------------------------------------------------------
    def _next_packet_id(self) -> int:
        self._packet_id = self._packet_id % 65535 + 1
        return self._packet_id

    def _send(self, header: int, body: bytes = b"") -> None:
        if self.sock is None:
            raise MqttError("нет соединения с брокером")
        data = bytes([header]) + _enc_varint(len(body)) + body
        try:
            self.sock.sendall(data)
        except OSError as exc:
            self.connected = False
            raise MqttError(f"ошибка отправки: {exc}") from exc
        self.last_send = time.monotonic()

    def _try_parse(self):
        buf = self._buf
        if len(buf) < 2:
            return None
        mult = 1
        value = 0
        idx = 1
        while True:
            if idx >= len(buf):
                return None
            b = buf[idx]
            idx += 1
            value += (b & 0x7F) * mult
            if not (b & 0x80):
                break
            mult *= 128
            if idx > 4:
                raise MqttError("некорректный пакет от брокера (remaining length)")
        if value > 256 * 1024:
            raise MqttError("слишком большой пакет от брокера")
        total = idx + value
        if len(buf) < total:
            return None
        header = buf[0]
        body = bytes(buf[idx:total])
        del buf[:total]
        return header, body

    def _read_packet(self, timeout: float):
        """Возвращает (header, body) или None по таймауту. Бросает MqttError при обрыве."""
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            pkt = self._try_parse()
            if pkt is not None:
                self.last_recv = time.monotonic()
                return pkt
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return None
            if self.sock is None:
                raise MqttError("нет соединения с брокером")
            try:
                self.sock.settimeout(min(remaining, 1.0))
                chunk = self.sock.recv(4096)
            except (socket.timeout, TimeoutError):
                continue
            except ssl.SSLWantReadError:
                continue
            except OSError as exc:
                self.connected = False
                raise MqttError(f"соединение потеряно: {exc}") from exc
            if not chunk:
                self.connected = False
                raise MqttError("брокер закрыл соединение")
            self._buf += chunk

    # -- публичные операции --------------------------------------------------
    def connect(self, will_topic: str | None = None, will_payload: bytes | str | None = None) -> "MiniMqttClient":
        try:
            sock = socket.create_connection((self.host, self.port), timeout=self.connect_timeout)
            if self.tls:
                ctx = ssl.create_default_context(cafile=self.ca_file or None)
                sock = ctx.wrap_socket(sock, server_hostname=self.host)
            sock.settimeout(0.25)
            self.sock = sock
            self._buf.clear()
            self._pending.clear()
            self._packet_id = 0
            flags = 0x02  # clean session
            payload = _mqtt_str(self.client_id)
            if will_topic:
                flags |= 0x04  # will flag, QoS 0, retain 0
                raw_will = will_payload.encode("utf-8") if isinstance(will_payload, str) else (will_payload or b"")
                payload += _mqtt_str(will_topic) + _mqtt_bytes(raw_will)
            if self.username:
                flags |= 0x80
                payload += _mqtt_str(self.username)
                if self.password:
                    flags |= 0x40
                    payload += _mqtt_str(self.password)
            variable = _mqtt_str("MQTT") + bytes([4, flags]) + struct.pack("!H", self.keepalive)
            self._send(0x10, variable + payload)
            deadline = time.monotonic() + self.connect_timeout
            while True:
                left = deadline - time.monotonic()
                if left <= 0:
                    raise MqttError("брокер не ответил на CONNECT")
                pkt = self._read_packet(left)
                if pkt is None:
                    continue
                header, body = pkt
                if header >> 4 == 2 and len(body) >= 2:
                    rc = body[1]
                    if rc != 0:
                        raise MqttError(f"брокер отклонил подключение (CONNACK код {rc})")
                    break
                raise MqttError(f"неожиданный пакет от брокера (тип {header >> 4})")
            self.connected = True
            self.last_send = self.last_recv = time.monotonic()
            return self
        except Exception:
            self.close()
            raise

    def publish(self, topic: str, payload: bytes | str) -> None:
        raw = payload.encode("utf-8") if isinstance(payload, str) else bytes(payload)
        self._send(0x30, _mqtt_str(topic) + raw)  # QoS 0, retain 0

    def subscribe(self, filters: list[tuple[str, int]]) -> list[int]:
        pid = self._next_packet_id()
        body = struct.pack("!H", pid)
        for topic, qos in filters:
            body += _mqtt_str(topic) + bytes([qos & 0x03])
        self._send(0x82, body)
        deadline = time.monotonic() + self.connect_timeout
        while True:
            left = deadline - time.monotonic()
            if left <= 0:
                raise MqttError("брокер не ответил на SUBSCRIBE (SUBACK)")
            pkt = self._read_packet(left)
            if pkt is None:
                continue
            header, body = pkt
            ptype = header >> 4
            if ptype == 9:  # SUBACK
                if len(body) < 2 or struct.unpack_from("!H", body, 0)[0] != pid:
                    raise MqttError("некорректный SUBACK")
                return list(body[2:])
            if ptype == 3:  # PUBLISH, пришедший до SUBACK
                msg = self._decode_publish(header, body)
                if msg is not None:
                    self._pending.append(msg)
                continue
            # прочие пакеты (PINGRESP и т. п.) игнорируем

    @staticmethod
    def _decode_publish(header: int, body: bytes) -> tuple[str, bytes] | None:
        qos = (header >> 1) & 0x03
        pos = 0
        if len(body) < 2:
            raise MqttError("некорректный PUBLISH")
        tlen = struct.unpack_from("!H", body, 0)[0]
        pos = 2 + tlen
        if len(body) < pos:
            raise MqttError("некорректный PUBLISH")
        topic = body[2:pos].decode("utf-8", errors="replace")
        if qos > 0:
            pos += 2  # packet id (мы подписываемся только с QoS 0)
        return topic, body[pos:]

    def read_publish(self, timeout: float = 0.2) -> tuple[str, bytes] | None:
        """Ждёт входящий PUBLISH (QoS 0). None — если за timeout ничего не пришло."""
        if self._pending:
            return self._pending.popleft()
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            left = deadline - time.monotonic()
            if left <= 0:
                return None
            pkt = self._read_packet(left)
            if pkt is None:
                return None
            header, body = pkt
            ptype = header >> 4
            if ptype == 3:
                msg = self._decode_publish(header, body)
                if msg is not None:
                    return msg
            # PINGRESP, PUBACK, SUBACK и т. п. — игнорируем

    def ping(self) -> None:
        self._send(0xC0)  # PINGREQ; PINGRESP будет пропущен при чтении

    def close(self) -> None:
        self.connected = False
        sock = self.sock
        self.sock = None
        if sock is not None:
            try:
                sock.sendall(b"\xe0\x00")  # DISCONNECT (штатное закрытие, will не публикуется)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass


class MqttDeviceSimulator:
    """Логика виртуального контроллера для MQTT-режима (то же поведение, что в HTTP-цикле)."""

    def __init__(self, channels: int = 1, start: float = 32.0, dry_rate: float = 0.35, wet_rate: float = 4.0,
                 max_relays: int = 1, clock=time.monotonic):
        self.channels = max(1, min(8, int(channels)))
        self.dry_rate = dry_rate
        self.wet_rate = wet_rate
        self.max_relays = max(1, int(max_relays))
        self.clock = clock
        self.moisture = [max(3.0, min(95.0, start)) for _ in range(self.channels)]
        self.relay_on = [False] * self.channels
        self.job_end: list[float | None] = [None] * self.channels
        self.executed: dict[str, str] = {}  # id команды -> статус (антидубль)
        self.seq = 0
        self.started = self.clock()
        self.last = self.started
        self.fails: list[str] = []

    def tick(self, now: float | None = None) -> list[str]:
        """Обновляет влажность и таймеры полива; возвращает сообщения для журнала."""
        now = self.clock() if now is None else now
        dt_min = max(0.0, (now - self.last) / 60.0)
        self.last = now
        events: list[str] = []
        for i in range(self.channels):
            if self.relay_on[i]:
                self.moisture[i] = min(96.0, self.moisture[i] + self.wet_rate * dt_min)
                if self.job_end[i] is not None and now >= self.job_end[i]:
                    self.relay_on[i] = False
                    self.job_end[i] = None
                    events.append(f"канал {i + 1}: время вышло — «реле» выключено, влажность {self.moisture[i]:.1f}%")
            else:
                self.moisture[i] = max(3.0, self.moisture[i] - self.dry_rate * dt_min)
        return events

    def telemetry(self, now: float | None = None) -> dict:
        now = self.clock() if now is None else now
        self.seq += 1
        body = {
            "fw": FW_VERSION, "seq": self.seq,
            "rssi": -52, "uptime_sec": int(now - self.started),
            "readings": [{"ch": i + 1, "type": "soil_moisture", "value": round(self.moisture[i], 1)}
                         for i in range(self.channels)],
            "relays": {str(i + 1): ("on" if self.relay_on[i] else "off") for i in range(self.channels)},
            "faults": list(self.fails),
        }
        self.fails = []
        return body

    def status(self) -> dict:
        # Как в прошивке ESP32: ts — epoch-секунды (Kotlin поле ts не использует).
        return {"online": True, "fw": FW_VERSION, "ts": int(time.time())}

    @staticmethod
    def _to_int(value) -> int:
        try:
            return int(value or 0)
        except (TypeError, ValueError):
            return 0

    def handle_command(self, cmd: dict, now: float | None = None) -> tuple[str, dict, str]:
        """Обрабатывает одну команду. Возвращает (status, result, error) как HTTP-режим."""
        now = self.clock() if now is None else now
        cid = str(cmd.get("id") or "")
        ctype = str(cmd.get("type") or "")
        raw_payload = cmd.get("payload")
        payload = raw_payload if isinstance(raw_payload, dict) else {}
        status, result, error = "failed", {}, ""
        if cid in self.executed and ctype in ("water_on", "water_off", "stop_all"):
            # Как в прошивке (sendAck): статус done, но error/result.error = "already executed".
            status, result, error = "done", {"error": "already executed"}, "already executed"
        elif ctype == "water_on":
            ch = self._to_int(payload.get("channel"))
            dur = self._to_int(payload.get("duration_sec"))
            raw_exp = cmd.get("expires_at")
            exp = parse_iso(raw_exp if isinstance(raw_exp, str) else None)
            active = sum(1 for x in self.relay_on if x)
            if ch < 1 or ch > self.channels or dur <= 0:
                error = "bad channel or duration"
            elif dur > MAX_PULSE_SEC:
                error = "duration_sec out of range"
            elif exp is None or datetime.now(timezone.utc) > exp:
                error = "command expired"
            elif self.relay_on[ch - 1] or active >= self.max_relays:
                error = "busy: relay limit reached"
            else:
                self.relay_on[ch - 1] = True
                self.job_end[ch - 1] = now + dur
                status = "done"
                result = {"started": True, "channel": ch, "duration_sec": dur}
        elif ctype == "water_off":
            ch = self._to_int(payload.get("channel"))
            if ch < 1 or ch > self.channels:
                error = "bad channel"
            else:
                self.relay_on[ch - 1] = False
                self.job_end[ch - 1] = None
                status = "done"
        elif ctype == "stop_all":
            for i in range(self.channels):
                self.relay_on[i] = False
                self.job_end[i] = None
            status = "done"
        else:
            error = f"unsupported command: {ctype}"
        if error and status == "failed":
            result = {"error": error}
        if status == "done":
            self.executed[cid] = status
        return status, result, error


def _parse_broker(value: str) -> tuple[str, int]:
    """Разбирает 'HOST:PORT' (или '[IPv6]:PORT', 'HOST') → (host, port)."""
    value = (value or "").strip()
    if not value:
        raise ValueError("пустой адрес брокера")
    if value.startswith("["):
        host, sep, rest = value[1:].partition("]")
        if not sep or not host:
            raise ValueError("некорректный IPv6-адрес")
        port = int(rest[1:]) if rest.startswith(":") and len(rest) > 1 else 1883
        return host, port
    if ":" in value:
        host, _, port_text = value.rpartition(":")
        if not port_text.isdigit():
            raise ValueError("порт должен быть числом")
        return host or "127.0.0.1", int(port_text)
    return value, 1883


def _mqtt_ack_json(cid: str, status: str, result: dict, error: str) -> str:
    return json.dumps({"id": cid, "status": status, "result": result, "error": error},
                      ensure_ascii=False, separators=(",", ":"))


def _handle_mqtt_command(client: MiniMqttClient, sim: MqttDeviceSimulator, ack_topic: str, payload: bytes) -> None:
    """Разбирает JSON команды из MQTT и публикует ack {id,status,result,error}."""
    try:
        cmd = json.loads(payload.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        log("MQTT-команда: некорректный JSON — пропущено")
        return
    if not isinstance(cmd, dict):
        log("MQTT-команда: ожидался JSON-объект — пропущено")
        return
    cid = str(cmd.get("id") or "")
    if not cid:
        log("MQTT-команда без id — пропущена")
        return
    ctype = str(cmd.get("type") or "")
    try:
        status, result, error = sim.handle_command(cmd)
    except Exception as exc:  # noqa: BLE001 — «кривая» команда не должна ронять симулятор
        status, result, error = "failed", {"error": "internal error"}, "internal error"
        log(f"команда {cid}: внутренняя ошибка {type(exc).__name__}")
    client.publish(ack_topic, _mqtt_ack_json(cid, status, result, error))
    if status == "done":
        if error:
            log(f"команда {cid}: {ctype} — уже выполнена ранее (дубль)")
        else:
            log(f"команда {cid}: {ctype} выполнена")
    else:
        log(f"команда {cid}: {ctype} отклонена — {error}")


def _log_mqtt_topics(topics: dict[str, str]) -> None:
    for name in ("telemetry", "status", "ack", "cmd"):
        log(f"  {name}: {topics[name]}")


def run_mqtt(args) -> int:
    """MQTT-режим симулятора: исходящее подключение к брокеру, без HTTP-сервера."""
    token = args.token or ""
    if not token:
        print("Не указан токен устройства для MQTT-режима. Задайте --token sdk_... "
              "или переменную окружения SADOK_DEVICE_TOKEN.")
        return 2
    try:
        host, port = _parse_broker(args.broker)
    except ValueError as exc:
        print(f"Некорректный адрес брокера «{args.broker}»: {exc}. Пример: --broker 127.0.0.1:1883")
        return 2
    if port < 1 or port > 65535:
        print(f"Некорректный порт брокера: {port}")
        return 2

    h16 = hash16_for_token(token)
    topics = mqtt_topics(token, args.prefix)
    client_id = f"sadok-sim-{h16[:8]}-{secrets.token_hex(2)}"
    sim = MqttDeviceSimulator(channels=args.channels, start=args.start, dry_rate=args.dry_rate,
                              wet_rate=args.wet_rate, max_relays=args.max_relays)
    telemetry_interval = max(0.05, float(args.telemetry_interval))
    status_interval = max(1.0, float(args.status_interval))
    deadline = time.monotonic() + args.duration if args.duration and args.duration > 0 else None
    poll_interval = 0.2

    log(f"MQTT-режим: брокер {host}:{port}{' (TLS)' if args.tls else ''}, hash16={h16}, "
        f"каналов {sim.channels}, стартовая влажность {args.start:.0f}%")
    _log_mqtt_topics(topics)

    backoff = 1.0
    next_attempt = 0.0
    client: MiniMqttClient | None = None
    next_telemetry = 0.0
    next_status = 0.0

    try:
        while True:
            now = time.monotonic()
            if deadline is not None and now >= deadline:
                break

            if client is None:
                if now >= next_attempt:
                    candidate = MiniMqttClient(host, port, client_id, username=args.user, password=args.password,
                                               tls=args.tls, ca_file=args.ca_file)
                    try:
                        candidate.connect(will_topic=topics["status"], will_payload=WILL_PAYLOAD)
                        candidate.subscribe([(topics["cmd"], 0)])
                    except (OSError, ssl.SSLError, MqttError) as exc:
                        candidate.close()
                        log(f"не удалось подключиться к брокеру: {exc}; повтор через {backoff:.0f} с")
                        next_attempt = time.monotonic() + backoff
                        backoff = min(backoff * 2.0, 15.0)
                    else:
                        client = candidate
                        backoff = 1.0
                        now = time.monotonic()
                        next_telemetry = now
                        try:
                            client.publish(topics["status"], json.dumps(sim.status(), ensure_ascii=False,
                                                                        separators=(",", ":")))
                            next_status = now + status_interval
                        except MqttError as exc:
                            log(f"ошибка публикации статуса: {exc}")
                        log(f"подключено к брокеру {host}:{port}, подписка на {topics['cmd']}")
                if client is None:
                    delay = min(poll_interval, max(0.0, next_attempt - time.monotonic()))
                    if deadline is not None:
                        delay = min(delay, max(0.0, deadline - time.monotonic()))
                    if delay > 0:
                        time.sleep(delay)
                    continue

            try:
                now = time.monotonic()
                for event in sim.tick(now):
                    log(event)
                if now >= next_telemetry:
                    next_telemetry = now + telemetry_interval
                    client.publish(topics["telemetry"], json.dumps(sim.telemetry(now), ensure_ascii=False,
                                                                   separators=(",", ":")))
                if now >= next_status:
                    client.publish(topics["status"], json.dumps(sim.status(), ensure_ascii=False,
                                                                separators=(",", ":")))
                    next_status = now + status_interval
                if now - client.last_send >= max(1.0, client.keepalive / 2.0):
                    client.ping()
                msg = client.read_publish(poll_interval)
                if msg is not None:
                    topic, payload = msg
                    if topic == topics["cmd"]:
                        _handle_mqtt_command(client, sim, topics["ack"], payload)
                    else:
                        log(f"MQTT: сообщение в неожиданный топик {topic} — пропущено")
            except MqttError as exc:
                log(f"соединение с брокером потеряно: {exc}")
                client.close()
                client = None
                next_attempt = time.monotonic() + backoff
                backoff = min(backoff * 2.0, 15.0)
    except KeyboardInterrupt:
        log("Остановлено пользователем. Активные «реле» сброшены (как при перезагрузке контроллера).")
    finally:
        if client is not None:
            client.close()
        log("MQTT-режим остановлен.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Виртуальный контроллер автополива «Садок»")
    parser.add_argument("--server", default=os.environ.get("SADIK_SERVER", "http://127.0.0.1:8000"))
    parser.add_argument("--token", default=os.environ.get("SADIK_DEVICE_TOKEN", ""), help="токен устройства sdk_…")
    parser.add_argument("--channels", type=int, default=1, help="число каналов (1–8)")
    parser.add_argument("--start", type=float, default=32.0, help="стартовая влажность, %%")
    parser.add_argument("--dry-rate", type=float, default=0.35, help="скорость высыхания, %% в минуту")
    parser.add_argument("--wet-rate", type=float, default=4.0, help="скорость набора влаги при поливе, %% в минуту")
    parser.add_argument("--interval", type=float, default=5.0, help="интервал телеметрии, сек")
    parser.add_argument("--poll", type=float, default=2.0, help="интервал опроса команд, сек")
    parser.add_argument("--max-relays", type=int, default=1, help="сколько реле можно держать включёнными одновременно")
    # --- режим MQTT (удалённо через брокер; HTTP-сервер не используется) ---
    parser.add_argument("--mqtt", action="store_true", help="работать через MQTT-брокер (телефон и контроллер — клиенты брокера)")
    parser.add_argument("--broker", default="127.0.0.1:1883", help="адрес MQTT-брокера HOST:PORT (для --mqtt)")
    parser.add_argument("--tls", action="store_true", help="подключаться к брокеру по TLS с проверкой сертификата")
    parser.add_argument("--ca-file", default="", help="PEM-файл корневого сертификата брокера (для --tls, необязательно)")
    parser.add_argument("--user", default="", help="логин MQTT-брокера (необязательно)")
    parser.add_argument("--password", default="", help="пароль MQTT-брокера (необязательно)")
    parser.add_argument("--prefix", default="sadok/v1", help="префикс MQTT-топиков (по умолчанию sadok/v1)")
    parser.add_argument("--telemetry-interval", type=float, default=5.0, help="интервал телеметрии в MQTT-режиме, сек")
    parser.add_argument("--status-interval", type=float, default=30.0, help="интервал статуса online в MQTT-режиме, сек")
    parser.add_argument("--duration", type=float, default=0.0, help="время работы в MQTT-режиме, сек (0 — до Ctrl+C)")
    args = parser.parse_args()

    if args.mqtt:
        return run_mqtt(args)

    if not args.token:
        print("Не указан токен. Запустите: python scripts/simulate_device.py --token sdk_...")
        return 2
    channels = max(1, min(8, args.channels))
    base = args.server.rstrip("/")
    headers = {"Authorization": f"Bearer {args.token}", "Content-Type": "application/json"}

    moisture = [max(3.0, min(95.0, args.start)) for _ in range(channels)]
    relay_on = [False] * channels
    job_end: list[float | None] = [None] * channels
    executed: dict[str, str] = {}  # id команды -> статус выполнения (антидубль)
    seq = 0
    started = time.monotonic()
    last = started
    next_telemetry = started
    next_poll = started
    fails: list[str] = []
    log(f"Виртуальный контроллер запущен: {base}, каналов {channels}, стартовая влажность {args.start:.0f}%")

    with httpx.Client(timeout=8.0) as client:
        try:
            while True:
                now = time.monotonic()
                dt_min = (now - last) / 60.0
                last = now
                for i in range(channels):
                    if relay_on[i]:
                        moisture[i] = min(96.0, moisture[i] + args.wet_rate * dt_min)
                        if job_end[i] is not None and now >= job_end[i]:
                            relay_on[i] = False
                            job_end[i] = None
                            log(f"канал {i + 1}: время вышло — «реле» выключено, влажность {moisture[i]:.1f}%")
                    else:
                        moisture[i] = max(3.0, moisture[i] - args.dry_rate * dt_min)
                    # «протечка» аналога АЦП: значение вне 0..100 не отправляем
                # --- телеметрия ---
                if now >= next_telemetry:
                    next_telemetry = now + args.interval
                    seq += 1
                    body = {
                        "fw": "sadik-simulator/1.0", "seq": seq,
                        "rssi": -52, "uptime_sec": int(now - started),
                        "readings": [{"ch": i + 1, "type": "soil_moisture", "value": round(moisture[i], 1)} for i in range(channels)],
                        "relays": {str(i + 1): ("on" if relay_on[i] else "off") for i in range(channels)},
                        "faults": fails,
                    }
                    fails = []
                    try:
                        r = client.post(base + "/api/device/telemetry", json=body, headers=headers)
                        if r.status_code == 200:
                            data = r.json()
                            if data.get("warnings"):
                                log(f"сервер предупреждает: {'; '.join(data['warnings'])}")
                            if data.get("tick_error"):
                                log(f"ошибка планировщика на сервере: {data['tick_error']}")
                        elif r.status_code == 401:
                            log("ОШИБКА 401: неверный токен устройства")
                        else:
                            log(f"телеметрия отклонена: HTTP {r.status_code} {r.text[:200]}")
                    except httpx.HTTPError as exc:
                        log(f"нет связи с сервером: {exc}")
                # --- команды ---
                if now >= next_poll:
                    next_poll = now + args.poll
                    try:
                        r = client.get(base + "/api/device/commands", headers=headers)
                        if r.status_code != 200:
                            continue
                        commands = r.json().get("commands") or []
                    except (httpx.HTTPError, ValueError):
                        continue
                    for cmd in commands:
                        cid = cmd.get("id", "")
                        ctype = cmd.get("type", "")
                        payload = cmd.get("payload") or {}
                        status, result, error = "failed", {}, ""
                        if cid in executed and ctype in ("water_on", "water_off", "stop_all"):
                            status, error = "done", "already executed"
                        elif ctype == "water_on":
                            ch = int(payload.get("channel") or 0)
                            dur = int(payload.get("duration_sec") or 0)
                            exp = parse_iso(cmd.get("expires_at"))
                            active = sum(1 for x in relay_on if x)
                            if ch < 1 or ch > channels or dur <= 0:
                                error = "bad channel or duration"
                            elif exp is None or datetime.now(timezone.utc) > exp:
                                error = "command expired"
                            elif relay_on[ch - 1] or active >= args.max_relays:
                                error = "busy: relay limit reached"
                            else:
                                relay_on[ch - 1] = True
                                job_end[ch - 1] = now + dur
                                status = "done"
                                result = {"started": True, "channel": ch, "duration_sec": dur}
                                log(f"команда {cid[:8]}: water_on канал {ch} на {dur} с — «реле» включено")
                        elif ctype == "water_off":
                            ch = int(payload.get("channel") or 0)
                            if ch < 1 or ch > channels:
                                error = "bad channel"
                            else:
                                relay_on[ch - 1] = False
                                job_end[ch - 1] = None
                                status = "done"
                                log(f"команда {cid[:8]}: water_off канал {ch} — «реле» выключено")
                        elif ctype == "stop_all":
                            for i in range(channels):
                                relay_on[i] = False
                                job_end[i] = None
                            status = "done"
                            log(f"команда {cid[:8]}: stop_all — все «реле» выключены")
                        else:
                            error = f"unsupported command: {ctype}"
                            log(f"команда {cid[:8]} типа {ctype} отклонена (химия через автополив отключена)")
                        if error and status == "failed":
                            result = {"error": error}
                        try:
                            client.post(base + f"/api/device/commands/{cid}/ack",
                                        json={"status": status, "result": result}, headers=headers)
                        except httpx.HTTPError as exc:
                            log(f"не удалось подтвердить команду: {exc}")
                        if status == "done":
                            executed[cid] = status
                time.sleep(0.2)
        except KeyboardInterrupt:
            log("Остановлено пользователем. Активные «реле» сброшены (как при перезагрузке контроллера).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
