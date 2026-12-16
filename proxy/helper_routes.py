"""Passive route choice for new connections in the optional automatic Helper mode."""
from __future__ import annotations

import ctypes
import socket
import sys
import time
from collections import OrderedDict
from dataclasses import dataclass

from .utils import DC_DEFAULT_IPS


def _network(dc):
    """Consult the local IPv4 routing table. No probes, SSIDs or disk state."""
    if sys.platform == "win32":
        try:
            # MIB_IPFORWARDROW consists of 14 DWORDs. Keep only a process-local
            # hint for the next hop and interface, never the addresses themselves.
            row = (ctypes.c_uint32 * 14)()
            dst = int.from_bytes(socket.inet_aton(DC_DEFAULT_IPS[dc]), "little")
            if ctypes.windll.iphlpapi.GetBestRoute(ctypes.c_uint32(dst), 0, row) == 0:
                return hash(bytes(row)[12:20])
        except (AttributeError, OSError):
            pass
    return None


@dataclass
class _Route:
    attempted: float = -float("inf")
    confirmed: float = -float("inf")
    retry_after: float = 0.0
    latency: float | None = None
    transfer: float | None = None

    def score(self, media):
        # A quarter MiB is large enough for throughput to matter on media routes.
        return self.latency + (self.transfer or 0) if media else self.latency


class Observation:
    """One dial. Only data delivered to the local client counts as a reply."""
    def __init__(self, route, media, clock):
        self._route = route
        self._media = media
        self._clock = clock
        self._started = route.attempted = clock()
        self._connected = self._request = self._reply = None
        self._window = self._last = None
        self._bytes = 0

    def connected(self):
        self._connected = self._clock()

    def requested(self):
        if self._request is None:
            self._request = self._clock()

    def delivered(self, size):
        if size <= 4 or self._request is None:
            return
        route = self._route
        if self._reply is None:
            now = self._clock()
            self._reply = self._last = self._window = now
            # Exclude time spent waiting for Telegram to send its first request.
            cost = self._connected - self._started + now - self._request
            route.latency = cost if route.latency is None else .6 * route.latency + .4 * cost
            route.confirmed, route.retry_after = now, 0.0
        elif self._media:
            now = self._clock()
            if now - self._last > 1.5:
                self._window, self._bytes = now, 0
            else:
                self._bytes += size
                elapsed = now - self._window
                if self._bytes >= 128 * 1024 and elapsed >= .05:
                    cost = elapsed * (256 * 1024) / self._bytes
                    route.transfer = cost if route.transfer is None else .6 * route.transfer + .4 * cost
                    self._window, self._bytes = now, 0
            self._last = now

    def failed(self):
        # A late failure cannot suppress a route another connection has proved.
        if self._reply is None and self._route.confirmed < self._started:
            self._route.retry_after = self._clock() + 30.0

    def upstream_closed(self):
        if self._request is not None:
            self.failed()


class HelperRoutes:
    """Bounded, per-listener history. No client data is sent to two routes."""
    def __init__(self, *, network=_network, clock=time.monotonic):
        self._network, self._clock = network, clock
        self._networks = OrderedDict()

    def select(self, dc, media, backup):
        network = self._network(dc)
        history = self._networks.setdefault(network, {})
        self._networks.move_to_end(network)
        if len(self._networks) > 4:
            self._networks.popitem(last=False)
        key = (dc, media)
        now = self._clock()
        if key not in history or now - history[key][0] >= 600:
            history[key] = (now, _Route(), _Route(), _Route())
        _, primary, reserve, direct = history[key]
        helpers = []
        if now >= primary.retry_after:
            helpers.append((False, primary))
        if backup and now >= reserve.retry_after:
            helpers.append((True, reserve))
        if helpers and now >= direct.retry_after:
            helper = helpers[0][1]
            # Learn from distinct real connections. Don't send an entire burst
            # down an unmeasured path while the first sample is still pending.
            if helper.latency is None or direct.latency is None:
                if helper.latency is None and direct.latency is None:
                    prefer_direct = helper.attempted > direct.attempted
                elif direct.latency is None:
                    prefer_direct = now - direct.attempted >= 5
                else:
                    prefer_direct = now - helper.attempted < 5
            else:
                compare_rate = media and helper.transfer is not None and direct.transfer is not None
                prefer_direct = direct.score(compare_rate) < helper.score(compare_rate)
                # Sample the other route occasionally, only with new traffic.
                other = helper if prefer_direct else direct
                if now - other.attempted >= 120:
                    prefer_direct = not prefer_direct
            if prefer_direct:
                helpers = []
        return helpers, direct

    def observe(self, route, media):
        return Observation(route, media, self._clock)
