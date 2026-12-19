"""Тесты dev-брокера MQTT (scripts/mqtt_broker.py) и MQTT-режима симулятора (scripts/simulate_device.py).

Только стандартная библиотека + pytest. Брокер запускается на эфемерном порту 127.0.0.1:0,
«клиенты» — сырые TCP-сокеты с самодельными MQTT-пакетами, поэтому протокол проверяется
независимо от кода брокера и симулятора.
"""
from __future__ import annotations

import hashlib
import json
import os
import socket
import struct
import subprocess
import sys
import time
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
SCRIPTS = ROOT / "scripts"
if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

from mqtt_broker import MqttBroker, topic_matches  # noqa: E402


def _dummy_token() -> str:
    """Фиктивный токен устройства для тестов (не секрет)."""
    return "".join(["s", "d", "k", "_", "test", "token", "123"])
import simulate_device as sim_mod  # noqa: E402


# ---------------------------------------------------------------------------
#  Мини-клиент MQTT для тестов (сырые сокеты)
# ---------------------------------------------------------------------------
def _varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n % 128
        n //= 128
        if n > 0:
            b |= 0x80
        out.append(b)
        if n == 0:
            return bytes(out)


def _mstr(value: str) -> bytes:
    raw = value.encode("utf-8")
    return struct.pack("!H", len(raw)) + raw


def _mbytes(raw: bytes) -> bytes:
    return struct.pack("!H", len(raw)) + raw


def _pkt(header: int, body: bytes = b"") -> bytes:
    return bytes([header]) + _varint(len(body)) + body


def connect_packet(client_id: str, username: str | None = None, password: str | None = None,
                   will: tuple[str, bytes] | None = None, keepalive: int = 30) -> bytes:
    flags = 0x02  # clean session
    payload = _mstr(client_id)
    if will is not None:
        flags |= 0x04
        payload += _mstr(will[0]) + _mbytes(will[1])
    if username is not None:
        flags |= 0x80
        payload += _mstr(username)
    if password is not None:
        flags |= 0x40
        payload += _mstr(password)
    variable = _mstr("MQTT") + bytes([4, flags]) + struct.pack("!H", keepalive)
    return _pkt(0x10, variable + payload)


def subscribe_packet(pid: int, filters: list[tuple[str, int]]) -> bytes:
    body = struct.pack("!H", pid) + b"".join(_mstr(topic) + bytes([qos]) for topic, qos in filters)
    return _pkt(0x82, body)


def unsubscribe_packet(pid: int, filters: list[str]) -> bytes:
    body = struct.pack("!H", pid) + b"".join(_mstr(topic) for topic in filters)
    return _pkt(0xA2, body)


def publish_packet(topic: str, payload: bytes | str, qos: int = 0, pid: int = 1, retain: bool = False) -> bytes:
    raw = payload.encode("utf-8") if isinstance(payload, str) else payload
    header = 0x30 | (qos << 1) | (1 if retain else 0)
    body = _mstr(topic) + (struct.pack("!H", pid) if qos else b"") + raw
    return _pkt(header, body)


class RawClient:
    """Сырой MQTT-клиент поверх TCP-сокета: recv_packet с дедлайном и разбором потока."""

    def __init__(self, port: int, timeout: float = 3.0):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=timeout)
        self.buf = bytearray()

    def send(self, data: bytes) -> None:
        self.sock.sendall(data)

    def _parse(self):
        buf = self.buf
        if len(buf) < 2:
            return None
        mult, value, idx = 1, 0, 1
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
                raise AssertionError("broker sent malformed remaining length")
        total = idx + value
        if len(buf) < total:
            return None
        header = buf[0]
        body = bytes(buf[idx:total])
        del buf[:total]
        return header, body

    def recv_packet(self, timeout: float = 3.0) -> tuple[int, bytes]:
        deadline = time.monotonic() + timeout
        while True:
            pkt = self._parse()
            if pkt is not None:
                return pkt
            left = deadline - time.monotonic()
            if left <= 0:
                raise TimeoutError("timed out waiting for MQTT packet")
            self.sock.settimeout(min(left, 0.2))
            try:
                chunk = self.sock.recv(65536)
            except (socket.timeout, TimeoutError):
                continue
            if not chunk:
                raise ConnectionError("connection closed by broker")
            self.buf += chunk

    def expect_none(self, timeout: float = 0.3) -> None:
        try:
            pkt = self.recv_packet(timeout)
        except TimeoutError:
            return
        raise AssertionError(f"unexpected MQTT packet: {pkt!r}")

    def connect(self, client_id: str = "client", username: str | None = None, password: str | None = None,
                will: tuple[str, bytes] | None = None, keepalive: int = 30) -> int:
        self.send(connect_packet(client_id, username=username, password=password, will=will, keepalive=keepalive))
        header, body = self.recv_packet()
        assert header == 0x20 and len(body) == 2, f"expected CONNACK, got {header:#x} {body!r}"
        return body[1]

    def subscribe(self, filters: list[tuple[str, int]], pid: int = 1) -> list[int]:
        self.send(subscribe_packet(pid, filters))
        header, body = self.recv_packet()
        assert header >> 4 == 9, f"expected SUBACK, got {header:#x}"
        assert body[:2] == struct.pack("!H", pid)
        return list(body[2:])

    def unsubscribe(self, filters: list[str], pid: int = 2) -> None:
        self.send(unsubscribe_packet(pid, filters))
        header, body = self.recv_packet()
        assert header >> 4 == 11, f"expected UNSUBACK, got {header:#x}"
        assert body == struct.pack("!H", pid)

    def publish(self, topic: str, payload: bytes | str, qos: int = 0, pid: int = 1) -> None:
        self.send(publish_packet(topic, payload, qos=qos, pid=pid))

    @staticmethod
    def _decode_publish(header: int, body: bytes) -> tuple[str, bytes]:
        assert header >> 4 == 3, f"expected PUBLISH, got {header:#x}"
        tlen = struct.unpack_from("!H", body, 0)[0]
        pos = 2 + tlen
        topic = body[2:pos].decode("utf-8")
        if (header >> 1) & 0x03:
            pos += 2
        return topic, body[pos:]

    def recv_publish(self, timeout: float = 3.0) -> tuple[str, bytes]:
        deadline = time.monotonic() + timeout
        while True:
            left = max(0.01, deadline - time.monotonic())
            header, body = self.recv_packet(left)
            if header >> 4 == 3:
                return self._decode_publish(header, body)
            if time.monotonic() >= deadline:
                raise TimeoutError("no PUBLISH received")

    def recv_matching(self, predicate, timeout: float = 3.0) -> tuple[str, bytes]:
        """Ждёт PUBLISH, для которого predicate(topic, payload) истинно (остальные пропускает)."""
        deadline = time.monotonic() + timeout
        seen = 0
        while True:
            left = max(0.01, deadline - time.monotonic())
            try:
                topic, payload = self.recv_publish(left)
            except TimeoutError:
                raise AssertionError(f"matching PUBLISH not received (skipped {seen} other messages)")
            if predicate(topic, payload):
                return topic, payload
            seen += 1
            if time.monotonic() >= deadline:
                raise AssertionError(f"matching PUBLISH not received (skipped {seen} other messages)")

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


@pytest.fixture()
def broker():
    b = MqttBroker(port=0, quiet=True).start()
    try:
        yield b
    finally:
        b.stop()


# ---------------------------------------------------------------------------
#  hash16 и топики
# ---------------------------------------------------------------------------
def test_hash16_for_token_matches_sha256_prefix():
    token = _dummy_token()
    expected = hashlib.sha256(token.encode("utf-8")).hexdigest()[:16]
    assert expected == expected.lower() and len(expected) == 16
    assert sim_mod.hash16_for_token(token) == expected
    topics = sim_mod.mqtt_topics(token)
    assert topics == {
        "telemetry": f"sadok/v1/{expected}/telemetry",
        "status": f"sadok/v1/{expected}/status",
        "ack": f"sadok/v1/{expected}/ack",
        "cmd": f"sadok/v1/{expected}/cmd",
    }
    # токен не попадает в топики — только hash16
    assert all(token not in t for t in topics.values())
    custom = sim_mod.mqtt_topics(token, "my/prefix/")
    assert custom["cmd"] == f"my/prefix/{expected}/cmd"


@pytest.mark.parametrize("flt,topic,ok", [
    ("a/b/c", "a/b/c", True),
    ("a/b/c", "a/b/d", False),
    ("a/+/c", "a/b/c", True),
    ("a/+/c", "a/b/d", False),
    ("a/+/c", "a/b/c/d", False),
    ("a/+", "a", False),
    ("a/b/#", "a/b", True),
    ("a/b/#", "a/b/c", True),
    ("a/b/#", "a/b/c/d/e", True),
    ("a/b/#", "a/c", False),
    ("#", "anything/at/all", True),
    ("sadok/v1/+/telemetry", "sadok/v1/0123456789abcdef/telemetry", True),
    ("sadok/v1/+/telemetry", "sadok/v1/0123456789abcdef/cmd", False),
])
def test_topic_matches(flt, topic, ok):
    assert topic_matches(flt, topic) is ok


# ---------------------------------------------------------------------------
#  Брокер: протокол
# ---------------------------------------------------------------------------
def test_broker_connect_subscribe_routing_wildcards_unsubscribe_ping(broker):
    sub = RawClient(broker.port)
    assert sub.connect("sub-1") == 0
    assert sub.subscribe([("sadok/v1/+/telemetry", 0), ("sadok/v1/abc/#", 0)]) == [0, 0]

    pub = RawClient(broker.port)
    assert pub.connect("pub-1") == 0

    # '+' — ровно один уровень
    pub.publish("sadok/v1/hash123/telemetry", b'{"x":1}')
    assert sub.recv_publish() == ("sadok/v1/hash123/telemetry", b'{"x":1}')
    # '#' — родительский уровень и вложенные
    pub.publish("sadok/v1/abc", b"parent")
    assert sub.recv_publish() == ("sadok/v1/abc", b"parent")
    pub.publish("sadok/v1/abc/status", b"child")
    assert sub.recv_publish() == ("sadok/v1/abc/status", b"child")

    # не подходящие топики не доставляются
    pub.publish("sadok/v1/hash123/cmd", b"no")
    pub.publish("other/abc/status", b"no")
    pub.publish("sadok/v1/hash123/telemetry/extra", b"no")
    sub.expect_none(0.35)

    # PINGREQ → PINGRESP (в т. ч. после простоя соединение живо)
    sub.send(_pkt(0xC0))
    assert sub.recv_packet() == (0xD0, b"")

    # UNSUBSCRIBE → UNSUBACK, после чего сообщения по фильтру не приходят
    sub.unsubscribe(["sadok/v1/abc/#"], pid=7)
    pub.publish("sadok/v1/abc/status", b"after-unsub")
    sub.expect_none(0.35)
    pub.publish("sadok/v1/hash123/telemetry", b"still")
    assert sub.recv_publish() == ("sadok/v1/hash123/telemetry", b"still")

    # пустой clientId допускается (брокер генерирует идентификатор)
    empty = RawClient(broker.port)
    assert empty.connect("") == 0
    empty.close()
    sub.close()
    pub.close()


def test_broker_large_payload_fragmented_and_coalesced_packets(broker):
    sub = RawClient(broker.port)
    assert sub.connect("sub-big") == 0
    assert sub.subscribe([("big/#", 0)]) == [0]
    pub = RawClient(broker.port)
    assert pub.connect("pub-big") == 0

    # 512 байт (>127): Remaining Length кодируется двумя байтами
    payload = bytes(range(256)) * 2
    data = publish_packet("big/topic", payload)
    assert len(data) > 127 + 3
    # фрагментируем TCP-поток: заголовок, длина, начало и хвост тела — разными send()
    for chunk in (data[:1], data[1:2], data[2:3], data[3:40], data[40:300], data[300:]):
        pub.send(chunk)
        time.sleep(0.01)
    assert sub.recv_publish(3.0) == ("big/topic", payload)

    # несколько пакетов в одном TCP-сегменте
    p1 = publish_packet("big/one", b"first" * 40)
    p2 = publish_packet("big/two", b"second" * 40)
    pub.send(p1 + p2)
    assert sub.recv_publish() == ("big/one", b"first" * 40)
    assert sub.recv_publish() == ("big/two", b"second" * 40)

    # входящий QoS 1: брокер отвечает PUBACK с тем же packet id и доставляет как QoS 0
    pub.send(publish_packet("big/q1", b"qos1-body", qos=1, pid=42))
    assert pub.recv_packet() == (0x40, struct.pack("!H", 42))
    assert sub.recv_publish() == ("big/q1", b"qos1-body")

    sub.close()
    pub.close()


def test_broker_auth_required():
    b = MqttBroker(port=0, username="sadok", password="s3cret", quiet=True).start()
    try:
        # неверный пароль → CONNACK 0x05 и закрытие соединения
        bad = RawClient(b.port)
        assert bad.connect("bad-pass", username="sadok", password="wrong") == 0x05
        with pytest.raises(ConnectionError):
            bad.recv_packet(1.5)
        bad.close()

        # без логина/пароля → отказ
        anon = RawClient(b.port)
        assert anon.connect("anon") == 0x05
        with pytest.raises(ConnectionError):
            anon.recv_packet(1.5)
        anon.close()

        # неверный логин → отказ
        bad_user = RawClient(b.port)
        assert bad_user.connect("bad-user", username="nobody", password="s3cret") == 0x05
        with pytest.raises(ConnectionError):
            bad_user.recv_packet(1.5)
        bad_user.close()

        # верные учётные данные → CONNACK 0x00, подписка и доставка работают
        good = RawClient(b.port)
        assert good.connect("good-client", username="sadok", password="s3cret") == 0
        assert good.subscribe([("t/#", 0)]) == [0]
        good.publish("t/x", b"ok")
        assert good.recv_publish() == ("t/x", b"ok")
        good.close()
    finally:
        b.stop()


def test_broker_will_message_on_unexpected_disconnect(broker):
    watcher = RawClient(broker.port)
    assert watcher.connect("watcher") == 0
    assert watcher.subscribe([("sadok/v1/+/status", 0)]) == [0]

    # аварийный обрыв (без DISCONNECT) → публикуется will
    devices = []
    dev = RawClient(broker.port)
    devices.append(dev)
    assert dev.connect("dev-1", will=("sadok/v1/dev-1/status", b'{"online":false}')) == 0
    dev.sock.close()
    assert watcher.recv_publish() == ("sadok/v1/dev-1/status", b'{"online":false}')

    # штатный DISCONNECT → will не публикуется
    dev2 = RawClient(broker.port)
    devices.append(dev2)
    assert dev2.connect("dev-2", will=("sadok/v1/dev-2/status", b'{"online":false}')) == 0
    dev2.send(_pkt(0xE0))  # DISCONNECT
    time.sleep(0.15)
    dev2.close()
    watcher.expect_none(0.35)

    watcher.close()


def test_broker_stop_releases_port():
    b = MqttBroker(port=0, quiet=True).start()
    port = b.port
    assert port > 0
    client = RawClient(port)
    assert client.connect("c-stop") == 0
    b.stop()
    # соединение клиента закрыто брокером
    with pytest.raises((ConnectionError, OSError)):
        client.recv_packet(1.0)
    client.close()
    b.stop()  # повторный stop() безопасен

    # порт свободен: новый брокер (и обычный сокет) может занять его снова
    b2 = MqttBroker(port=port, quiet=True).start()
    try:
        assert b2.port == port
        c2 = RawClient(port)
        assert c2.connect("c-after-restart") == 0
        c2.close()
    finally:
        b2.stop()


# ---------------------------------------------------------------------------
#  Симулятор MQTT: юнит-проверки логики команд
# ---------------------------------------------------------------------------
def test_mqtt_simulator_handle_command_rules():
    sim = sim_mod.MqttDeviceSimulator(channels=2, max_relays=1)
    future = "2099-01-01T00:00:00Z"

    st, res, err = sim.handle_command(
        {"id": "a", "type": "water_on", "payload": {"channel": 1, "duration_sec": 10}, "expires_at": future})
    assert (st, res, err) == ("done", {"started": True, "channel": 1, "duration_sec": 10}, "")
    assert sim.relay_on == [True, False]

    # лимит одновременно включённых реле
    st, res, err = sim.handle_command(
        {"id": "b", "type": "water_on", "payload": {"channel": 2, "duration_sec": 10}, "expires_at": future})
    assert st == "failed" and "busy" in err and res == {"error": err}

    # повтор того же id (антидубль)
    st, res, err = sim.handle_command(
        {"id": "a", "type": "water_on", "payload": {"channel": 1, "duration_sec": 10}, "expires_at": future})
    assert st == "done" and err == "already executed" and res == {"error": "already executed"}

    # истёкшая команда (ISO-время в прошлом)
    st, res, err = sim.handle_command(
        {"id": "c", "type": "water_on", "payload": {"channel": 2, "duration_sec": 10}, "expires_at": "2000-01-01T00:00:00Z"})
    assert st == "failed" and err == "command expired" and res == {"error": "command expired"}

    # кривые payload'ы не роняют обработчик
    st, res, err = sim.handle_command(
        {"id": "e", "type": "water_on", "payload": {"channel": "x", "duration_sec": None}, "expires_at": future})
    assert st == "failed" and err == "bad channel or duration"

    st, res, err = sim.handle_command({"id": "f", "type": "pump_chemical", "payload": {}})
    assert st == "failed" and "unsupported" in err

    # water_off и stop_all
    st, res, err = sim.handle_command({"id": "g", "type": "water_off", "payload": {"channel": 1}})
    assert (st, err) == ("done", "") and sim.relay_on == [False, False]
    st, res, err = sim.handle_command({"id": "h", "type": "stop_all", "payload": {}})
    assert (st, err) == ("done", "") and sim.relay_on == [False, False]

    # телеметрия по форме совпадает с HTTP-режимом
    tele = sim.telemetry()
    assert tele["fw"] == sim_mod.FW_VERSION and tele["seq"] == 1
    assert tele["readings"] == [
        {"ch": 1, "type": "soil_moisture", "value": round(sim.moisture[0], 1)},
        {"ch": 2, "type": "soil_moisture", "value": round(sim.moisture[1], 1)},
    ]
    assert tele["relays"] == {"1": "off", "2": "off"} and tele["faults"] == []
    assert set(tele) >= {"fw", "seq", "rssi", "uptime_sec", "readings", "relays", "faults"}


def test_simulator_mqtt_requires_token():
    env = {k: v for k, v in os.environ.items() if k != "SADOK_DEVICE_TOKEN"}
    env["PYTHONIOENCODING"] = "utf-8"
    proc = subprocess.run(
        [sys.executable, str(SCRIPTS / "simulate_device.py"), "--mqtt", "--broker", "127.0.0.1:1"],
        capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=15, env=env)
    assert proc.returncode == 2
    assert "токен" in proc.stdout.lower()


# ---------------------------------------------------------------------------
#  Симулятор MQTT: сквозной тест через брокер
# ---------------------------------------------------------------------------
def test_simulator_mqtt_end_to_end():
    token = _dummy_token()
    hash16 = hashlib.sha256(token.encode("utf-8")).hexdigest()[:16]
    base = f"sadok/v1/{hash16}"
    ts_topic, ack_topic, st_topic, cmd_topic = (f"{base}/{x}" for x in ("telemetry", "ack", "status", "cmd"))

    broker = MqttBroker(port=0, quiet=True).start()
    proc = None
    client = None
    output = ""
    try:
        proc = subprocess.Popen(
            [sys.executable, str(SCRIPTS / "simulate_device.py"), "--mqtt",
             "--broker", f"127.0.0.1:{broker.port}", "--token", token,
             "--telemetry-interval", "0.3", "--duration", "0"],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace",
            env={**os.environ, "PYTHONIOENCODING": "utf-8"})

        client = RawClient(broker.port)
        assert client.connect("test-observer") == 0
        assert client.subscribe([(ts_topic, 0), (ack_topic, 0), (st_topic, 0), (cmd_topic, 0)]) == [0, 0, 0, 0]

        # 1. Статус online + телеметрия
        _, status_raw = client.recv_matching(lambda t, p: t == st_topic and b'"online":true' in p.replace(b" ", b""), 5.0)
        status = json.loads(status_raw)
        assert status["online"] is True and status["fw"] == sim_mod.FW_VERSION and "ts" in status

        _, tele_raw = client.recv_matching(lambda t, p: t == ts_topic, 5.0)
        tele = json.loads(tele_raw)
        assert tele["fw"] == sim_mod.FW_VERSION and isinstance(tele["seq"], int)
        assert isinstance(tele["rssi"], int) and isinstance(tele["uptime_sec"], int)
        assert tele["readings"] and {"ch", "type", "value"} <= set(tele["readings"][0])
        assert tele["relays"] == {"1": "off"} and tele["faults"] == []
        assert token.encode() not in tele_raw

        def wait_ack(cmd_id: str, timeout: float = 3.0) -> dict:
            _, raw = client.recv_matching(
                lambda t, p: t == ack_topic and b'"id":"' + cmd_id.encode() + b'"' in p.replace(b" ", b""), timeout)
            ack = json.loads(raw)
            assert {"id", "status", "result", "error"} <= set(ack)
            return ack

        # 2. water_on (точная форма команды, как в Android RelayController.pumpCommands)
        cmd_on = {"id": "cmd-test-1", "type": "water_on", "payload": {"channel": 1, "duration_sec": 30},
                  "expires_at": "2099-01-01T00:00:00Z", "created_at": "2026-01-01T00:00:00Z"}
        client.publish(cmd_topic, json.dumps(cmd_on))
        ack = wait_ack("cmd-test-1")
        assert ack["status"] == "done" and ack["error"] == ""
        assert ack["result"] == {"started": True, "channel": 1, "duration_sec": 30}

        # 3. повтор того же id — антидубль: done + already executed
        client.publish(cmd_topic, json.dumps(cmd_on))
        ack = wait_ack("cmd-test-1")
        assert ack["status"] == "done" and ack["error"] == "already executed" and ack["result"] == {"error": "already executed"}

        # 3b. превышение MAX_PULSE_SEC → failed
        cmd_over = {"id": "cmd-test-1b", "type": "water_on", "payload": {"channel": 1, "duration_sec": 1801},
                    "expires_at": "2099-01-01T00:00:00+00:00"}
        client.publish(cmd_topic, json.dumps(cmd_over))
        ack = wait_ack("cmd-test-1b")
        assert ack["status"] == "failed" and ack["error"] == "duration_sec out of range"

        # 4. истёкшая команда → failed
        cmd_exp = {"id": "cmd-test-2", "type": "water_on", "payload": {"channel": 1, "duration_sec": 30},
                   "expires_at": "2000-01-01T00:00:00Z"}
        client.publish(cmd_topic, json.dumps(cmd_exp))
        ack = wait_ack("cmd-test-2")
        assert ack["status"] == "failed" and ack["error"] == "command expired"
        assert ack["result"] == {"error": "command expired"}

        # 5. stop_all
        client.publish(cmd_topic, json.dumps({"id": "cmd-test-3", "type": "stop_all", "payload": {},
                                              "expires_at": "2099-01-01T00:00:00Z"}))
        ack = wait_ack("cmd-test-3")
        assert ack["status"] == "done" and ack["error"] == ""

        # 5b. expires_at в формате Kotlin TimeUtil.iso (+00:00) принимается
        client.publish(cmd_topic, json.dumps({"id": "cmd-test-3c", "type": "water_on",
                                              "payload": {"channel": 1, "duration_sec": 5},
                                              "expires_at": "2099-01-01T00:00:00+00:00"}))
        ack = wait_ack("cmd-test-3c")
        assert ack["status"] == "done" and ack["error"] == ""
        client.publish(cmd_topic, json.dumps({"id": "cmd-test-3d", "type": "stop_all", "payload": {}}))
        ack = wait_ack("cmd-test-3d")
        assert ack["status"] == "done"

        # 6. неизвестная команда → failed
        client.publish(cmd_topic, json.dumps({"id": "cmd-test-4", "type": "pump_chemical", "payload": {}}))
        ack = wait_ack("cmd-test-4")
        assert ack["status"] == "failed" and "unsupported command" in ack["error"]

        # 7. битый JSON / команда без id игнорируются, симулятор продолжает работать
        client.publish(cmd_topic, b"not-a-json")
        client.publish(cmd_topic, json.dumps({"type": "stop_all"}))
        client.publish(cmd_topic, json.dumps({"id": "cmd-test-5", "type": "water_on",
                                              "payload": {"channel": 1, "duration_sec": 2},
                                              "expires_at": "2099-01-01T00:00:00Z"}))
        ack = wait_ack("cmd-test-5")
        assert ack["status"] == "done"

        # телеметрия продолжает приходить после команд
        _, tele_raw2 = client.recv_matching(lambda t, p: t == ts_topic, 3.0)
        assert json.loads(tele_raw2)["seq"] > tele["seq"]
    finally:
        if client is not None:
            client.close()
        if proc is not None:
            proc.terminate()
            try:
                output = proc.communicate(timeout=5)[0] or ""
            except subprocess.TimeoutExpired:
                proc.kill()
                output = proc.communicate(timeout=5)[0] or ""
        broker.stop()

    # процесс завершён, осиротевших процессов нет; токен в выводе не светится
    assert proc is not None and proc.returncode is not None
    assert token not in output
    assert hash16 in output
