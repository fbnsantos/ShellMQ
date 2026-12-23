#!/usr/bin/env python3
"""
mole — TCP tunnel over MQTT (like `ssh -L`, through the same broker as the shell).

The device only needs outbound access to the broker, as for the shell. Typical use: reach a
TCP service on the robot (e.g. zenoh-bridge-ros2dds, foxglove_bridge) from your machine.

  # on the device (separate process: does not touch the shell service)
  python tunnel.py serve   --broker BROKER --device-id sentinel001 --allow 127.0.0.1:7447

  # on your machine: local port 7447 -> device 127.0.0.1:7447
  python tunnel.py forward --broker BROKER --device-id sentinel001 -L 7447:127.0.0.1:7447

Topics (under shell/<device_id>/tunnel/):
  open                  <- client asks for a connection   {"conn", "host", "port"}
  <conn>/opened         -> server answers                 {"ok", "error"}
  <conn>/up             <- data client -> device          4-byte sequence number + bytes (none: EOF)
  <conn>/down           -> data device -> client          4-byte sequence number + bytes (none: EOF)
  <conn>/close          <> either side aborts the connection

Data goes with QoS 1 and a sequence number: a lost or reordered chunk closes the connection
(TCP above it reconnects) instead of corrupting the stream.
"""

import argparse
import json
import logging
import os
import queue
import socket
import struct
import threading
import time
import uuid

import paho.mqtt.client as mqtt
try:
    from paho.mqtt.enums import CallbackAPIVersion
    _MQTT_V2 = True
except ImportError:
    _MQTT_V2 = False

logging.basicConfig(level=logging.INFO, format="%(asctime)s [TUNNEL] %(levelname)s %(message)s", datefmt="%H:%M:%S")
log = logging.getLogger("mole-tunnel")

CHUNK = 32 * 1024        # bytes per MQTT message
MAX_IN_FLIGHT = 64       # unacknowledged messages per process before the readers block (backpressure)
OPEN_TIMEOUT = 10.0      # s


def make_client(client_id):
    if _MQTT_V2:
        c = mqtt.Client(callback_api_version=CallbackAPIVersion.VERSION2, client_id=client_id)
    else:
        c = mqtt.Client(client_id=client_id)
    c.max_inflight_messages_set(MAX_IN_FLIGHT)
    return c


class Conn:
    """One TCP connection carried over MQTT: socket <-> (topic_tx, topic_rx)."""

    def __init__(self, tunnel, conn_id, sock, topic_tx, topic_rx, topic_close):
        self.tunnel = tunnel
        self.conn_id = conn_id
        self.sock = sock
        self.topic_tx = topic_tx
        self.topic_rx = topic_rx
        self.topic_close = topic_close
        self.rx = queue.Queue()
        self.seq_tx = 0
        self.seq_rx = 0
        self.alive = True
        self.bytes_tx = 0
        self.bytes_rx = 0
        self.tx_done = False
        self.rx_done = False
        self.state_lock = threading.Lock()

    def start(self):
        threading.Thread(target=self._reader, daemon=True, name=f"rd-{self.conn_id}").start()
        threading.Thread(target=self._writer, daemon=True, name=f"wr-{self.conn_id}").start()

    def _reader(self):
        """socket -> MQTT; at EOF an empty chunk carries the half-close, in sequence with the data"""
        try:
            while self.alive:
                data = self.sock.recv(CHUNK)
                self._send(data)
                if not data:
                    self.done(tx=True)
                    return
        except OSError:
            pass
        self.close(notify=True)

    def _send(self, data):
        self.tunnel.publish(self.topic_tx, struct.pack(">I", self.seq_tx) + data)
        self.seq_tx = (self.seq_tx + 1) & 0xFFFFFFFF
        self.bytes_tx += len(data)

    def _writer(self):
        """MQTT -> socket"""
        while True:
            data = self.rx.get()
            if data is None:
                return
            try:
                if data:
                    self.sock.sendall(data)
                    self.bytes_rx += len(data)
                else:
                    self.sock.shutdown(socket.SHUT_WR)
                    self.done(rx=True)
                    return
            except OSError:
                self.close(notify=True)
                return

    def done(self, tx=False, rx=False):
        """Both directions finished cleanly: close without a close message (the peer finishes on its own)."""
        with self.state_lock:
            self.tx_done |= tx
            self.rx_done |= rx
            finished = self.tx_done and self.rx_done
        if finished:
            self.close(notify=False)

    def on_data(self, payload):
        if len(payload) < 4:
            return
        seq = struct.unpack(">I", payload[:4])[0]
        if seq != self.seq_rx:
            log.error("[%s] chunk %d expected, %d received: closing", self.conn_id, self.seq_rx, seq)
            self.close(notify=True)
            return
        self.seq_rx = (self.seq_rx + 1) & 0xFFFFFFFF
        self.rx.put(payload[4:])

    def close(self, notify):
        with self.state_lock:
            if not self.alive:
                return
            self.alive = False
        if notify:
            self.tunnel.publish(self.topic_close, b"", slot=False)
        self.rx.put(None)
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()
        self.tunnel.forget(self)
        log.info("[%s] closed (%d B out, %d B in)", self.conn_id, self.bytes_tx, self.bytes_rx)


class Tunnel:
    def __init__(self, args, role):
        self.args = args
        self.base = f"shell/{args.device_id}/tunnel"
        self.conns = {}
        self.lock = threading.Lock()
        self.in_flight = threading.Semaphore(MAX_IN_FLIGHT)
        self.mids = {}        # mid -> holds an in_flight slot
        self.early = set()
        self.mid_lock = threading.Lock()
        self.client = make_client(f"mole-tunnel-{role}-{args.device_id}-{uuid.uuid4().hex[:6]}")
        if args.username:
            self.client.username_pw_set(args.username, args.password or None)
        if args.tls:
            self.client.tls_set()
        self.client.on_connect = self._on_connect
        self.client.on_message = self._on_message
        self.client.on_publish = self._on_publish
        self.connected = threading.Event()

    # ── MQTT ────────────────────────────────────────────────────────────────
    def connect(self):
        self.client.connect(self.args.broker, self.args.port, keepalive=30)
        self.client.loop_start()
        if not self.connected.wait(15):
            raise SystemExit(f"could not connect to the broker {self.args.broker}:{self.args.port}")

    def _on_connect(self, client, userdata, flags, rc, properties=None):
        if rc != 0:
            log.error("broker refused the connection: rc=%s", rc)
            return
        log.info("connected to %s:%d", self.args.broker, self.args.port)
        try:
            # small interactive messages (DDS discovery, RViz requests) must not wait for Nagle
            client.socket().setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except (OSError, AttributeError):
            pass
        self.subscribe()
        self.connected.set()

    def _on_publish(self, client, userdata, mid, *rest):
        with self.mid_lock:
            if mid not in self.mids:
                self.early.add(mid)   # acknowledged before publish() recorded it
                return
            slot = self.mids.pop(mid)
        if slot:
            self.in_flight.release()

    def publish(self, topic, payload, slot=True):
        """QoS 1 publish; data messages (slot) hold an in-flight slot until the broker acknowledges
        them, which bounds memory and makes the socket readers wait when the link is slow."""
        if slot:
            self.in_flight.acquire()
        info = self.client.publish(topic, payload, qos=1)
        if info.rc != mqtt.MQTT_ERR_SUCCESS:
            if slot:
                self.in_flight.release()
            raise OSError(f"MQTT publish failed rc={info.rc}")
        with self.mid_lock:
            if info.mid in self.early:
                self.early.discard(info.mid)
            else:
                self.mids[info.mid] = slot
                slot = False
        if slot:
            self.in_flight.release()

    def _on_message(self, client, userdata, msg):
        parts = msg.topic[len(self.base) + 1:].split("/")
        if len(parts) == 1 and parts[0] == "open":
            self.on_open(msg.payload)
            return
        if len(parts) != 2:
            return
        conn_id, kind = parts
        with self.lock:
            conn = self.conns.get(conn_id)
        if kind == "opened":
            self.on_opened(conn_id, msg.payload)
        elif conn is None:
            return
        elif kind == self.rx_kind:
            conn.on_data(msg.payload)
        elif kind == "close" and conn.alive:
            conn.close(notify=False)

    def add(self, conn):
        with self.lock:
            self.conns[conn.conn_id] = conn

    def forget(self, conn):
        with self.lock:
            self.conns.pop(conn.conn_id, None)


class Server(Tunnel):
    rx_kind = "up"

    def __init__(self, args):
        super().__init__(args, "serve")
        self.allow = set(args.allow)

    def subscribe(self):
        self.client.subscribe(f"{self.base}/open", qos=1)
        self.client.subscribe(f"{self.base}/+/up", qos=1)
        self.client.subscribe(f"{self.base}/+/close", qos=1)
        log.info("serving %s, allowed: %s", self.base, ", ".join(sorted(self.allow)))

    def on_open(self, payload):
        try:
            req = json.loads(payload.decode())
            conn_id, host, port = req["conn"], req["host"], int(req["port"])
        except Exception as e:
            log.error("invalid open request: %s", e)
            return
        threading.Thread(target=self._open, args=(conn_id, host, port), daemon=True).start()

    def _open(self, conn_id, host, port):
        reply = f"{self.base}/{conn_id}/opened"
        if f"{host}:{port}" not in self.allow:
            log.warning("[%s] %s:%d refused (not in --allow)", conn_id, host, port)
            self.publish(reply, json.dumps({"ok": False, "error": f"{host}:{port} not allowed"}), slot=False)
            return
        try:
            sock = socket.create_connection((host, port), timeout=5)
            sock.settimeout(None)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError as e:
            log.warning("[%s] %s:%d: %s", conn_id, host, port, e)
            self.publish(reply, json.dumps({"ok": False, "error": str(e)}), slot=False)
            return
        conn = Conn(self, conn_id, sock, f"{self.base}/{conn_id}/down", None, f"{self.base}/{conn_id}/close")
        self.add(conn)
        conn.start()
        self.publish(reply, json.dumps({"ok": True}), slot=False)
        log.info("[%s] open -> %s:%d", conn_id, host, port)

    def on_opened(self, conn_id, payload):
        pass

    def run(self):
        self.connect()
        while True:
            time.sleep(3600)


class Forwarder(Tunnel):
    rx_kind = "down"

    def __init__(self, args):
        super().__init__(args, "fwd")
        self.pending = {}   # conn_id -> (Event, [reply])
        lport, host, rport = args.L.split(":")
        self.lport, self.rhost, self.rport = int(lport), host, int(rport)

    def subscribe(self):
        self.client.subscribe(f"{self.base}/+/opened", qos=1)
        self.client.subscribe(f"{self.base}/+/down", qos=1)
        self.client.subscribe(f"{self.base}/+/close", qos=1)

    def on_open(self, payload):
        pass

    def on_opened(self, conn_id, payload):
        p = self.pending.get(conn_id)
        if p:
            p[1].append(json.loads(payload.decode()))
            p[0].set()

    def _handle(self, sock, addr):
        conn_id = uuid.uuid4().hex[:10]
        conn = Conn(self, conn_id, sock, f"{self.base}/{conn_id}/up", None, f"{self.base}/{conn_id}/close")
        self.add(conn)   # registered before the open, so no early data is lost
        ev, reply = threading.Event(), []
        self.pending[conn_id] = (ev, reply)
        self.publish(f"{self.base}/open", json.dumps({"conn": conn_id, "host": self.rhost, "port": self.rport}), slot=False)
        ok = ev.wait(OPEN_TIMEOUT)
        self.pending.pop(conn_id, None)
        if not ok or not reply[0].get("ok"):
            log.error("[%s] the device did not open %s:%d: %s", conn_id, self.rhost, self.rport,
                      reply[0].get("error") if reply else "no answer (is `tunnel.py serve` running on the device?)")
            conn.close(notify=False)
            return
        log.info("[%s] %s:%d -> %s %s:%d", conn_id, addr[0], addr[1], self.args.device_id, self.rhost, self.rport)
        conn.start()

    def run(self):
        self.connect()
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.args.bind, self.lport))
        srv.listen(16)
        log.info("listening on %s:%d -> %s %s:%d", self.args.bind, self.lport, self.args.device_id, self.rhost, self.rport)
        while True:
            sock, addr = srv.accept()
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            threading.Thread(target=self._handle, args=(sock, addr), daemon=True).start()


def main():
    p = argparse.ArgumentParser(description="mole tunnel — TCP port forwarding over MQTT")
    p.add_argument("mode", choices=["serve", "forward"])
    p.add_argument("--broker", default="localhost")
    p.add_argument("--port", type=int, default=1883)
    p.add_argument("--username")
    p.add_argument("--password")
    p.add_argument("--tls", action="store_true", help="Enable TLS (port 1883 changes to --tls-port)")
    p.add_argument("--tls-port", type=int, default=int(os.environ.get("MOLE_TLS_PORT") or 8883),
                   help="Port used with --tls when --port is left at 1883 (default: $MOLE_TLS_PORT or 8883; use 1883 for brokers with TLS on 1883)")
    p.add_argument("--device-id", required=True)
    p.add_argument("--allow", action="append", default=[], help="serve: host:port the clients may open (repeatable)")
    p.add_argument("-L", help="forward: local_port:remote_host:remote_port")
    p.add_argument("--bind", default="127.0.0.1", help="forward: local address to listen on")
    p.add_argument("--debug", action="store_true")
    args = p.parse_args()
    if args.debug:
        logging.getLogger().setLevel(logging.DEBUG)
    if args.tls and args.port == 1883:
        args.port = args.tls_port
    if args.mode == "serve":
        if not args.allow:
            p.error("serve needs at least one --allow host:port")
        Server(args).run()
    else:
        if not args.L:
            p.error("forward needs -L local_port:remote_host:remote_port")
        Forwarder(args).run()


if __name__ == "__main__":
    main()
