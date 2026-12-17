"""Start the bundled Windows relay and translate its private pipe protocol."""

import errno
import ipaddress
import json
import os
import re
import subprocess
import sys
import threading
import time
from pathlib import Path
from queue import Empty, Full, Queue

from utils.windows_network import _watch_network

_FRAME_LIMIT = 16 * 1024
_STARTUP_TIMEOUT = 8.0
_CONTROL_TIMEOUT = 4.0
_STOP_GRACE = 3.5
_STATS_INTERVAL = 0.5


def bundled_engine():
    root = getattr(sys, "_MEIPASS", None)
    if sys.platform == "win32" and getattr(sys, "frozen", False) and root:
        return Path(root) / "tgproxy-native" / "tgproxy-engine.exe"
    return None


def compatible_configuration(config, client_path, default_buffer_size):
    """Use Rust only for routes and settings implemented by both engines."""
    if (config.fallback_cfproxy or config.disable_secure or config.fake_tls_domain
            or config.proxy_protocol or config.buffer_size != default_buffer_size
            or config.cfproxy_worker_domains or config.pool_size and config.dc_redirects
            or config.helper_mode in ("tls-pin", "legacy") and config.helper_host):
        return None
    try:
        bind = ipaddress.IPv4Address(config.host)
        if not bind.is_loopback or type(config.port) is not int or not 1 <= config.port <= 65535:
            return None
        if re.fullmatch(r"[0-9A-Fa-f]{32}", config.secret) is None:
            return None
        options = {
            "schema": 1,
            "bind": f"{bind}:{config.port}",
            "secret": config.secret,
            "client_executable": client_path,
            "test_data_centers": bool(config.force_test_dc),
        }
        frame = _encode(options)
    except (TypeError, ValueError):
        return None
    return frame if len(frame) <= _FRAME_LIMIT else None


def _encode(record):
    return (json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")


def _read_events(output, messages, closed):
    try:
        while frame := output.readline(_FRAME_LIMIT + 1):
            if len(frame) > _FRAME_LIMIT or not frame.endswith(b"\n"):
                return
            record = json.loads(frame)
            if not isinstance(record, dict) or record.get("schema") != 1:
                return
            messages.put_nowait(record)
    except (OSError, ValueError, Full):
        pass
    finally:
        closed.set()


_STAT_FIELDS = {
    "connections_total": ("accepted",),
    "connections_bad": ("denied", "invalid_handshakes"),
    "connections_tcp_fallback": ("tcp_connections",),
    "connections_ws": ("websocket_connections",),
    "connections_helper": ("helper_connections",),
    "connections_cfproxy": ("worker_connections",),
    "bytes_up": ("bytes_up",),
    "bytes_down": ("bytes_down",),
}


class WindowsEngine:
    def __init__(self, path, frame, address, stats):
        self.path = path
        self.frame = frame
        self.address = address
        self.stats = stats
        self.ready = threading.Event()

    def run(self, stop_requested):
        if stop_requested.is_set():
            self.frame = None
            return
        environment = {key: value for key, value in os.environ.items()
                       if not key.startswith(("_PYI_", "_MEIPASS"))}
        try:
            process = subprocess.Popen([str(self.path)], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                       stderr=subprocess.DEVNULL, env=environment,
                                       cwd=self.path.parent,
                                       creationflags=subprocess.CREATE_NO_WINDOW)
        except BaseException:
            self.frame = None
            raise
        reader, messages, closed = None, Queue(maxsize=4), threading.Event()
        initial = {name: getattr(self.stats, name) for name in _STAT_FIELDS}
        try:
            reader = threading.Thread(target=_read_events, args=(process.stdout, messages, closed),
                                      daemon=True, name="native-proxy-pipe")
            reader.start()
            try:
                self._send(process, self.frame)
            finally:
                self.frame = None
            self._monitor(process, messages, closed, stop_requested, initial)
        finally:
            self.ready.clear()
            self.stats.connections_active = 0
            self._stop(process)
            if reader is not None and reader.is_alive():
                reader.join()
            process.stdout.close()
            process.stdin.close()

    def _monitor(self, process, messages, closed, stop_requested, initial):
        changed = threading.Event()

        def network_changed(online, replaced):
            if online and replaced:
                changed.set()

        unregister = _watch_network(network_changed)
        try:
            self._control(process, messages, closed, stop_requested, initial, changed)
        finally:
            unregister()

    def _control(self, process, messages, closed, stop_requested, initial, changed):
        pending, deadline = "ready", time.monotonic() + _STARTUP_TIMEOUT
        while not stop_requested.is_set():
            try:
                record = messages.get(timeout=0.1)
            except Empty:
                if stop_requested.is_set():
                    break
                now = time.monotonic()
                if closed.is_set() or process.poll() is not None:
                    raise RuntimeError("Native proxy connection closed")
                if pending is None and changed.is_set():
                    changed.clear()
                    self._send(process, _encode({"schema": 1, "command": "network_changed"}))
                    pending, deadline = "network_changed", now + _CONTROL_TIMEOUT
                elif now >= deadline:
                    if pending:
                        raise TimeoutError("Native proxy did not respond")
                    self._send(process, _encode({"schema": 1, "command": "stats"}))
                    pending, deadline = "stats", now + _CONTROL_TIMEOUT
                continue
            event = record.get("event")
            if event == "error" and record.get("code") == "address_in_use":
                raise OSError(errno.EADDRINUSE, "Proxy port is already in use")
            if pending is None or event != pending:
                raise RuntimeError("Native proxy returned an unexpected response")
            if event == "ready":
                if record.get("address") != self.address:
                    raise RuntimeError("Native proxy bound an unexpected address")
                self.ready.set()
            elif event == "stats":
                if record.get("ready") is not True:
                    raise RuntimeError("Native proxy listener stopped")
                self._apply_stats(record, initial)
            pending, deadline = None, time.monotonic() + _STATS_INTERVAL

    def _apply_stats(self, record, initial):
        totals = {name: initial[name] + sum(_counter(record, key) for key in keys)
                  for name, keys in _STAT_FIELDS.items()}
        active = _counter(record, "active")
        # A Worker connection is already included in the WebSocket total.
        ws = record["websocket_connections"]
        workers = record["worker_connections"]
        relays = _counter(record, "relay_connections")
        totals["connections_ws"] = initial["connections_ws"] + max(0, ws - workers)
        change = totals["bytes_down"] - self.stats.bytes_down
        for name, total in totals.items():
            setattr(self.stats, name, total)
        self.stats.connections_active = active
        if change > 4:
            routes = [name for name, count in (
                ("TCP", record["tcp_connections"]), ("Helper", record["helper_connections"]),
                ("Cloudflare", workers), ("Relay", relays), ("WebSocket", ws - workers - relays),
            ) if count > 0]
            # Aggregate counters cannot identify the sender on a mixed route.
            self.stats.received(change, routes[0] if len(routes) == 1 else "")

    @staticmethod
    def _send(process, frame):
        process.stdin.write(frame)
        process.stdin.flush()

    def _stop(self, process):
        if process.poll() is not None:
            return
        try:
            self._send(process, _encode({"schema": 1, "command": "stop"}))
        except OSError:
            pass
        try:
            process.wait(timeout=_STOP_GRACE)
        except subprocess.TimeoutExpired:
            try:
                process.terminate()
            finally:
                # The tray must keep this worker registered until its listener is gone.
                process.wait()


def _counter(record, name):
    value = record.get(name)
    if type(value) is not int or not 0 <= value < 2**64:
        raise RuntimeError("Invalid native proxy statistic")
    return value
