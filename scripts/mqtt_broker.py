#!/usr/bin/env python3
"""Минимальный MQTT 3.1.1 брокер для локальной разработки и тестов «Садка».

Только стандартная библиотека Python. НЕ для продакшена: нет TLS, нет ретеншена,
нет QoS 1/2 при доставке (входящий QoS 1 подтверждается PUBACK и пересылается как QoS 0),
нет keepalive-контроля и ACL. Поддерживает:

  * CONNECT / CONNACK (протокол "MQTT", уровень 4; will-поля разбираются);
  * опциональную проверку username/password (CONNACK 0x05 при несовпадении);
  * SUBSCRIBE (несколько фильтров, SUBACK с granted QoS 0), UNSUBSCRIBE / UNSUBACK;
  * PUBLISH QoS 0 (+ входящий QoS 1 с PUBACK); маршрутизация по фильтрам `+` и `#`;
  * PINGREQ / PINGRESP, DISCONNECT; will-сообщение публикуется при обрыве связи.

Пример:
    python scripts/mqtt_broker.py --host 127.0.0.1 --port 1883
    python scripts/mqtt_broker.py --port 1883 --user sadok --password secret --verbose

Использование из кода:
    from mqtt_broker import MqttBroker
    broker = MqttBroker(port=0)
    broker.start()
    print(broker.port)
    broker.stop()
"""
from __future__ import annotations

import argparse
import hmac
import secrets
import socket
import struct
import sys
import threading
import time

MAX_PACKET_SIZE = 64 * 1024  # защитный лимит на размер одного MQTT-пакета


# ---------------------------------------------------------------------------
#  Кодирование/декодирование пакетов
# ---------------------------------------------------------------------------
def encode_varint(n: int) -> bytes:
    """Кодирует Remaining Length (1..4 байта, base-128)."""
    if n < 0:
        raise ValueError("remaining length must be >= 0")
    out = bytearray()
    while True:
        b = n % 128
        n //= 128
        if n > 0:
            b |= 0x80
        out.append(b)
        if n == 0:
            break
        if len(out) > 4:
            raise ValueError("remaining length too large")
    return bytes(out)


def frame(header: int, body: bytes = b"") -> bytes:
    """Собирает MQTT-пакет: первый байт (тип+флаги), Remaining Length, тело."""
    return bytes([header]) + encode_varint(len(body)) + body


def mqtt_str(s: str) -> bytes:
    raw = s.encode("utf-8")
    return struct.pack("!H", len(raw)) + raw


class ProtocolError(Exception):
    """Некорректный пакет от клиента."""


class _ConnClosed(Exception):
    """Соединение закрыто (нормально или из-за ошибки)."""


class _Reader:
    """Курсор для разбора тела пакета."""

    def __init__(self, data: bytes):
        self.data = data
        self.pos = 0

    def remaining(self) -> int:
        return len(self.data) - self.pos

    def u8(self) -> int:
        if self.pos + 1 > len(self.data):
            raise ProtocolError("truncated packet")
        v = self.data[self.pos]
        self.pos += 1
        return v

    def u16(self) -> int:
        if self.pos + 2 > len(self.data):
            raise ProtocolError("truncated packet")
        v = struct.unpack_from("!H", self.data, self.pos)[0]
        self.pos += 2
        return v

    def bytes_string(self) -> bytes:
        n = self.u16()
        if self.pos + n > len(self.data):
            raise ProtocolError("truncated string")
        raw = self.data[self.pos:self.pos + n]
        self.pos += n
        return raw

    def string(self) -> str:
        return self.bytes_string().decode("utf-8", errors="replace")

    def rest(self) -> bytes:
        raw = self.data[self.pos:]
        self.pos = len(self.data)
        return raw


def topic_matches(topic_filter: str, topic: str) -> bool:
    """Проверяет соответствие топика фильтру MQTT (`+` — один уровень, `#` — остаток).

    `#` соответствует и родительскому уровню: `a/b/#` совпадает с `a/b`, `a/b/c`, ...
    """
    f_levels = topic_filter.split("/")
    t_levels = topic.split("/")
    i = 0
    while i < len(f_levels):
        f = f_levels[i]
        if f == "#":
            # '#' допустим только последним уровнем фильтра
            return i == len(f_levels) - 1
        if i >= len(t_levels):
            return False
        if f != "+" and f != t_levels[i]:
            return False
        i += 1
    return i == len(t_levels)


def _try_parse_packet(buf: bytearray, max_size: int = MAX_PACKET_SIZE):
    """Пытается извлечь пакет из буфера. None — данных ещё недостаточно."""
    if len(buf) < 2:
        return None
    multiplier = 1
    value = 0
    idx = 1
    while True:
        if idx >= len(buf):
            return None
        b = buf[idx]
        idx += 1
        value += (b & 0x7F) * multiplier
        if not (b & 0x80):
            break
        multiplier *= 128
        if idx > 4:
            raise ProtocolError("malformed remaining length")
    if value > max_size:
        raise ProtocolError(f"packet too large ({value} bytes > {max_size})")
    total = idx + value
    if len(buf) < total:
        return None
    header = buf[0]
    body = bytes(buf[idx:total])
    del buf[:total]
    return header, body


def _publish_frame(topic: str, payload: bytes) -> bytes:
    return frame(0x30, mqtt_str(topic) + payload)


# ---------------------------------------------------------------------------
#  Клиент брокера
# ---------------------------------------------------------------------------
class _Client:
    def __init__(self, sock: socket.socket, addr):
        self.sock = sock
        self.addr = addr
        self.client_id = ""
        self.connected = False
        self.subs: list[str] = []
        self.buf = bytearray()
        self.send_lock = threading.Lock()
        self.will_topic: str | None = None
        self.will_payload = b""
        self.clean_disconnect = False
        self.closed = False

    def send(self, data: bytes) -> bool:
        if self.closed:
            return False
        with self.send_lock:
            try:
                self.sock.sendall(data)
                return True
            except OSError:
                return False

    def close(self) -> None:
        self.closed = True
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass


# ---------------------------------------------------------------------------
#  Брокер
# ---------------------------------------------------------------------------
class MqttBroker:
    """Потокобезопасный MQTT 3.1.1 брокер (QoS 0) для локальных тестов."""

    def __init__(self, host: str = "127.0.0.1", port: int = 0,
                 username: str | None = None, password: str | None = None,
                 verbose: bool = False, quiet: bool = False):
        self.host = host
        self._port = int(port)
        self.username = username
        self.password = password
        self.verbose = verbose
        self.quiet = quiet
        self._sock: socket.socket | None = None
        self._running = False
        self._lock = threading.Lock()
        self._log_lock = threading.Lock()
        self._clients: dict[int, _Client] = {}
        self._threads: list[threading.Thread] = []
        self._accept_thread: threading.Thread | None = None

    # -- сервис ------------------------------------------------------------
    @property
    def port(self) -> int:
        """Фактически занятый порт (актуален после start(), в т. ч. при port=0)."""
        return self._port

    def log(self, msg: str) -> None:
        if self.quiet:
            return
        with self._log_lock:
            try:
                print(f"[mqtt-broker] {msg}", flush=True)
            except OSError:
                pass

    def vlog(self, msg: str) -> None:
        if self.verbose:
            self.log(msg)

    def start(self) -> "MqttBroker":
        if self._running:
            return self
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host, self._port))
        sock.listen(16)
        sock.settimeout(0.2)
        self._sock = sock
        self._port = sock.getsockname()[1]
        self._running = True
        self._accept_thread = threading.Thread(target=self._accept_loop, name="mqtt-accept", daemon=True)
        self._accept_thread.start()
        auth = " (auth required)" if self.username is not None else ""
        self.log(f"listening on {self.host}:{self._port}{auth}")
        return self

    def stop(self) -> None:
        """Закрывает слушающий сокет и все соединения, ждёт завершения потоков."""
        self._running = False
        sock = self._sock
        self._sock = None
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass
        with self._lock:
            clients = list(self._clients.values())
            threads = list(self._threads)
            self._clients.clear()
            self._threads.clear()
        for cl in clients:
            cl.close()
        accept = self._accept_thread
        self._accept_thread = None
        if accept is not None and accept is not threading.current_thread():
            accept.join(timeout=1.0)
        for t in threads:
            if t is not threading.current_thread():
                t.join(timeout=1.0)
        self.log("stopped")

    def __enter__(self) -> "MqttBroker":
        return self.start()

    def __exit__(self, *exc) -> None:
        self.stop()

    # -- приём соединений ----------------------------------------------------
    def _accept_loop(self) -> None:
        while self._running:
            sock = self._sock
            if sock is None:
                break
            try:
                conn, addr = sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            if not self._running:
                try:
                    conn.close()
                except OSError:
                    pass
                break
            conn.settimeout(0.5)
            cl = _Client(conn, addr)
            t = threading.Thread(target=self._serve, args=(cl,), name="mqtt-client", daemon=True)
            with self._lock:
                self._clients[id(cl)] = cl
                self._threads.append(t)
            self.vlog(f"ACCEPT from {addr[0]}:{addr[1]}")
            t.start()

    # -- чтение пакетов ------------------------------------------------------
    def _read_packet(self, cl: _Client):
        """Возвращает (header, body), None при таймауте, бросает _ConnClosed."""
        while self._running and not cl.closed:
            try:
                pkt = _try_parse_packet(cl.buf)
            except ProtocolError as exc:
                self.log(f"clientId={cl.client_id or '?'}: protocol error: {exc}")
                raise _ConnClosed(str(exc))
            if pkt is not None:
                return pkt
            try:
                chunk = cl.sock.recv(4096)
            except socket.timeout:
                continue
            except OSError:
                raise _ConnClosed("socket error")
            if not chunk:
                raise _ConnClosed("eof")
            cl.buf += chunk
        raise _ConnClosed("stopping")

    def _serve(self, cl: _Client) -> None:
        try:
            while self._running and not cl.closed:
                pkt = self._read_packet(cl)
                if pkt is None:
                    continue
                header, body = pkt
                if not self._handle_packet(cl, header, body):
                    break
        except _ConnClosed as exc:
            reason = str(exc)
            if self.verbose and reason not in ("eof", "disconnect"):
                self.log(f"clientId={cl.client_id or '?'}: closed ({reason})")
        except Exception as exc:  # noqa: BLE001 — поток не должен ронять брокер
            self.log(f"clientId={cl.client_id or '?'}: internal error: {type(exc).__name__}")
        finally:
            cl.closed = True
            with self._lock:
                self._clients.pop(id(cl), None)
            if cl.connected and cl.will_topic and not cl.clean_disconnect:
                self.log(f"DISCONNECT clientId={cl.client_id} (unexpected, publish will)")
                try:
                    self._route(cl.will_topic, cl.will_payload)
                except Exception:  # noqa: BLE001
                    pass
            elif cl.connected:
                self.log(f"DISCONNECT clientId={cl.client_id}")
            try:
                cl.sock.close()
            except OSError:
                pass

    # -- обработка пакетов ---------------------------------------------------
    def _handle_packet(self, cl: _Client, header: int, body: bytes) -> bool:
        """Обрабатывает пакет. False — завершить соединение."""
        ptype = header >> 4
        if ptype == 1:  # CONNECT
            if cl.connected:
                self.log(f"clientId={cl.client_id}: second CONNECT — closing")
                return False
            self._handle_connect(cl, body)
            return True
        if not cl.connected:
            self.vlog(f"first packet is not CONNECT (type={ptype}) — closing")
            return False
        if ptype == 3:  # PUBLISH
            self._handle_publish(cl, header, body)
        elif ptype == 4:  # PUBACK (на входящие QoS 1 мы отвечаем сами)
            pass
        elif ptype == 8:  # SUBSCRIBE
            self._handle_subscribe(cl, body)
        elif ptype == 10:  # UNSUBSCRIBE
            self._handle_unsubscribe(cl, body)
        elif ptype == 12:  # PINGREQ
            self.vlog(f"PINGREQ clientId={cl.client_id}")
            cl.send(frame(0xD0))
        elif ptype == 14:  # DISCONNECT
            cl.clean_disconnect = True
            return False
        elif ptype in (6, 7):  # PUBREL / PUBCOMP — QoS 2 не поддерживаем
            self.log(f"clientId={cl.client_id}: QoS 2 flow not supported — closing")
            return False
        else:
            self.vlog(f"clientId={cl.client_id}: unsupported packet type {ptype} — closing")
            return False
        return True

    def _handle_connect(self, cl: _Client, body: bytes) -> None:
        r = _Reader(body)
        try:
            proto = r.string()
            level = r.u8()
            flags = r.u8()
            keepalive = r.u16()
        except ProtocolError as exc:
            cl.send(frame(0x20, b"\x00\x01"))
            raise _ConnClosed(f"bad CONNECT: {exc}")
        if proto != "MQTT" or level != 4:
            self.log(f"CONNECT rejected: unsupported protocol {proto!r} level {level}")
            cl.send(frame(0x20, b"\x00\x01"))
            raise _ConnClosed("unacceptable protocol version")

        clean_session = bool(flags & 0x02)
        will_flag = bool(flags & 0x04)
        will_qos = (flags >> 3) & 0x03
        will_retain = bool(flags & 0x20)
        has_password = bool(flags & 0x40)
        has_username = bool(flags & 0x80)
        if flags & 0x01:
            raise _ConnClosed("reserved CONNECT flag set")
        if will_qos > 2 or (not will_flag and (will_qos != 0 or will_retain)):
            raise _ConnClosed("malformed CONNECT flags")

        try:
            client_id = r.string()
            if will_flag:
                cl.will_topic = r.string()
                cl.will_payload = r.bytes_string()
            username = r.bytes_string() if has_username else None
            password = r.bytes_string() if has_password else None
        except ProtocolError as exc:
            raise _ConnClosed(f"bad CONNECT payload: {exc}")

        if not client_id:
            client_id = "auto-" + secrets.token_hex(6)
        cl.client_id = client_id

        if self.username is not None:
            user_ok = username is not None and hmac.compare_digest(username, self.username.encode("utf-8"))
            if self.password is not None:
                pass_ok = password is not None and hmac.compare_digest(password, self.password.encode("utf-8"))
            else:
                pass_ok = True
            if not (user_ok and pass_ok):
                self.log(f"CONNECT clientId={client_id} rejected: not authorized")
                cl.send(frame(0x20, b"\x00\x05"))
                raise _ConnClosed("not authorized")

        cl.connected = True
        extra = f" clean={int(clean_session)} keepalive={keepalive}" if self.verbose else ""
        self.log(f"CONNECT clientId={client_id}{extra}")
        cl.send(frame(0x20, b"\x00\x00"))

    def _handle_publish(self, cl: _Client, header: int, body: bytes) -> None:
        qos = (header >> 1) & 0x03
        retain = bool(header & 0x01)
        if qos == 3:
            raise _ConnClosed("invalid QoS 3")
        if qos == 2:
            self.log(f"PUBLISH clientId={cl.client_id}: QoS 2 not supported — closing")
            raise _ConnClosed("QoS 2 not supported")
        r = _Reader(body)
        try:
            topic = r.string()
        except ProtocolError as exc:
            raise _ConnClosed(f"bad PUBLISH: {exc}")
        if not topic:
            raise _ConnClosed("empty PUBLISH topic")
        pid = None
        if qos == 1:
            try:
                pid = r.u16()
            except ProtocolError as exc:
                raise _ConnClosed(f"bad PUBLISH: {exc}")
        payload = r.rest()
        if qos == 1:
            if not cl.send(frame(0x40, struct.pack("!H", pid))):
                raise _ConnClosed("send PUBACK failed")
        self.log(f"PUBLISH clientId={cl.client_id} topic={topic} bytes={len(payload)} qos={qos}"
                 + (" retain" if retain else ""))
        self._route(topic, payload)

    def _handle_subscribe(self, cl: _Client, body: bytes) -> None:
        r = _Reader(body)
        try:
            pid = r.u16()
            filters: list[str] = []
            while r.remaining() > 0:
                f = r.string()
                q = r.u8()
                if not f or q > 2:
                    raise ProtocolError("bad subscription filter")
                filters.append(f)
        except ProtocolError as exc:
            raise _ConnClosed(f"bad SUBSCRIBE: {exc}")
        if not filters:
            raise _ConnClosed("empty SUBSCRIBE")
        with self._lock:
            for f in filters:
                if f not in cl.subs:
                    cl.subs.append(f)
        codes = bytes([0x00] * len(filters))
        if not cl.send(frame(0x90, struct.pack("!H", pid) + codes)):
            raise _ConnClosed("send SUBACK failed")
        for f in filters:
            self.log(f"SUBSCRIBE clientId={cl.client_id} topic={f}")

    def _handle_unsubscribe(self, cl: _Client, body: bytes) -> None:
        r = _Reader(body)
        try:
            pid = r.u16()
            filters: list[str] = []
            while r.remaining() > 0:
                filters.append(r.string())
        except ProtocolError as exc:
            raise _ConnClosed(f"bad UNSUBSCRIBE: {exc}")
        with self._lock:
            for f in filters:
                if f in cl.subs:
                    cl.subs.remove(f)
        if not cl.send(frame(0xB0, struct.pack("!H", pid))):
            raise _ConnClosed("send UNSUBACK failed")
        for f in filters:
            self.log(f"UNSUBSCRIBE clientId={cl.client_id} topic={f}")

    def _route(self, topic: str, payload: bytes) -> int:
        """Рассылает PUBLISH QoS 0 всем подписчикам, чьи фильтры подходят к топику."""
        data = _publish_frame(topic, payload)
        with self._lock:
            targets = [cl for cl in self._clients.values()
                       if cl.connected and any(topic_matches(f, topic) for f in cl.subs)]
        delivered = 0
        for cl in targets:
            if cl.send(data):
                delivered += 1
        self.vlog(f"ROUTE topic={topic} bytes={len(payload)} subscribers={delivered}")
        return delivered


# ---------------------------------------------------------------------------
#  CLI
# ---------------------------------------------------------------------------
def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Минимальный MQTT 3.1.1 брокер для локальной разработки «Садка» (без TLS, только для тестов).")
    parser.add_argument("--host", default="127.0.0.1", help="адрес прослушивания (по умолчанию 127.0.0.1)")
    parser.add_argument("--port", type=int, default=1883, help="порт (по умолчанию 1883; 0 — любой свободный)")
    parser.add_argument("--user", default=None, help="требовать указанный username (необязательно)")
    parser.add_argument("--password", default=None, help="требовать указанный password (вместе с --user)")
    parser.add_argument("--verbose", action="store_true", help="подробные журналы (PINGREQ, маршрутизация и т. п.)")
    args = parser.parse_args(argv)

    if args.password is not None and args.user is None:
        parser.error("--password используется только вместе с --user")

    broker = MqttBroker(host=args.host, port=args.port, username=args.user,
                        password=args.password, verbose=args.verbose)
    try:
        broker.start()
    except OSError as exc:
        print(f"[mqtt-broker] failed to bind {args.host}:{args.port}: {exc}", file=sys.stderr, flush=True)
        return 1
    if args.user is not None:
        print("[mqtt-broker] authentication required (user/password from CLI)", flush=True)
    print("[mqtt-broker] press Ctrl+C to stop", flush=True)
    try:
        while True:
            time.sleep(0.5)
    except KeyboardInterrupt:
        print("\n[mqtt-broker] stopping...", flush=True)
    finally:
        broker.stop()
    return 0


if __name__ == "__main__":
    sys.exit(main())
