"""Passive route choice for new connections in the optional automatic Helper mode."""
from __future__ import annotations

import ctypes
import socket
import sys
import time
from collections import OrderedDict
from dataclasses import dataclass

from .utils import DC_DEFAULT_IPS

_RETRY = 30.0
_TRIAL = 5.0
_RESAMPLE = 120.0
_WINDOW_BYTES = 128 * 1024
_ESTIMATE_BYTES = 512 * 1024
_MAX_GAP = 1.5
_IDLE = 10.0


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


@dataclass(eq=False)
class _Route:
    attempted: float = -float("inf")
    attempts: int = 0
    confirmed: int = 0
    failed: int = 0
    retry_after: float = 0.0
    probe_until: float = 0.0
    last_interruption: float = -float("inf")
    degraded_until: float = 0.0
    latency: float | None = None
    transfer: float | None = None

    def score(self, media):
        return self.latency + (self.transfer or 0) if media else self.latency

    def available(self, now):
        return now >= max(self.retry_after, self.probe_until)

    def needs_probe(self, now):
        return 0 < self.retry_after <= now or 0 < self.degraded_until <= now

    def interrupted(self, now):
        # A single pause or reset is not enough to switch a working path.
        if now - self.last_interruption <= _RETRY:
            self.degraded_until = now + _RETRY
            self.last_interruption = -float("inf")
        else:
            self.last_interruption = now


@dataclass
class _History:
    created: float
    primary: _Route
    reserve: _Route
    direct: _Route
    preferred: _Route | None = None
    compared: float = -float("inf")

    def prefer_direct(self, helper, now, media):
        direct = self.direct
        # Give a recovering path just one new connection. Its concurrent
        # neighbours keep using the fallback until a real reply arrives.
        if helper.needs_probe(now):
            return False
        if direct.needs_probe(now):
            return True
        if helper is self.reserve and helper.latency is None and direct.latency is not None:
            return True
        if helper.latency is None or direct.latency is None:
            if helper.latency is None and direct.latency is None:
                # Windows can timestamp several parallel downloads identically.
                if media and helper.attempted == direct.attempted:
                    return helper.attempts > direct.attempts
                return helper.attempted > direct.attempted
            if direct.latency is None:
                return now - direct.attempted >= 5
            return now - helper.attempted < 5
        compare_rate = media and helper.transfer is not None and direct.transfer is not None
        previous = self.preferred
        if previous not in (helper, direct):
            previous = helper
        other = direct if previous is helper else helper
        if other.score(compare_rate) < previous.score(compare_rate) * .85:
            previous, other = other, previous
        self.preferred = previous
        # Use real connections only. One exploratory request per interval.
        if now - max(other.attempted, self.compared) >= _RESAMPLE:
            self.compared = now
            return other is direct
        return previous is direct


def _smooth(previous, value):
    return value if previous is None else (3 * previous + value) / 4


class Observation:
    """One dial. Only data delivered to the local client counts as a reply."""
    def __init__(self, route, media, clock):
        self._route = route
        self._media = media
        self._clock = clock
        self._started = route.attempted = clock()
        route.attempts += 1
        self._attempt = route.attempts
        if route.needs_probe(self._started):
            route.probe_until = self._started + _TRIAL
        self._connected = self._request = self._reply = None
        self._received = self._last = None
        self._closed = False
        self._wait = 0.0
        self._bytes = self._active_bytes = 0

    def connected(self):
        self._connected = self._clock()

    def requested(self):
        if self._request is None:
            self._request = self._clock()
        elif self._media and self._last is not None and self._clock() - self._last > _MAX_GAP:
            # A seek or the next file after a pause starts a new sample.
            self._reset_burst()
            self._last = self._clock()

    def received(self):
        # Stop the network timer before decrypting and draining to the client.
        self._received = self._clock()

    def _reset_burst(self):
        self._bytes = self._active_bytes = 0
        self._wait = 0.0

    def delivered(self, size):
        received, self._received = self._received, None
        if size <= 4 or self._request is None:
            return
        route = self._route
        # A late reply on an old socket must not clear a newer failure or
        # replace a fresher first-response estimate, even in one clock tick.
        if self._attempt <= route.failed or (self._reply is None and self._attempt < route.confirmed):
            return
        now = self._clock()
        if received is None:
            received = now
        if self._reply is None:
            self._reply = self._last = now
            # Exclude time spent waiting for Telegram to send its first request.
            cost = self._connected - self._started + max(0, received - self._request)
            route.latency = _smooth(route.latency, cost)
            route.confirmed = self._attempt
            route.retry_after = route.probe_until = 0.0
            if now >= route.degraded_until:
                route.degraded_until = 0.0
        elif self._media:
            wait = received - self._last
            if wait < 0 or wait > _MAX_GAP:
                if (_MAX_GAP < wait <= _IDLE and self._active_bytes >= _WINDOW_BYTES
                        and self._attempt == route.confirmed):
                    route.interrupted(now)
                self._reset_burst()
            else:
                self._bytes += size
                self._active_bytes += size
                self._wait += wait
                if self._bytes >= _WINDOW_BYTES and self._wait >= .05:
                    cost = self._wait * _ESTIMATE_BYTES / self._bytes
                    route.transfer = _smooth(route.transfer, cost)
                    self._bytes, self._wait = 0, 0.0
            self._last = now

    def failed(self):
        # A late failure cannot suppress a route another connection has proved.
        route = self._route
        if self._reply is None and self._attempt > max(route.confirmed, route.failed):
            route.failed = self._attempt
            route.retry_after = self._clock() + _RETRY
            route.probe_until = route.degraded_until = 0.0
            route.last_interruption = -float("inf")
            route.latency = route.transfer = None

    def upstream_closed(self, *, interrupted=False):
        # A reset can surface in the sender and reader on the same loop turn.
        if self._closed:
            return
        self._closed = True
        if self._reply is not None:
            if interrupted and self._attempt == self._route.confirmed and self._attempt > self._route.failed:
                self._route.interrupted(self._clock())
        elif self._request is not None:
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
        if key not in history or now - history[key].created >= 600:
            history[key] = _History(now, _Route(), _Route(), _Route())
        state = history[key]
        primary, reserve, direct = state.primary, state.reserve, state.direct
        helpers = []
        if primary.available(now):
            helpers.append((False, primary))
        if backup and reserve.available(now):
            helpers.append((True, reserve))
        helpers.sort(key=lambda pair: pair[1].degraded_until > now)
        if helpers and direct.available(now):
            helper = helpers[0][1]
            if helper.degraded_until > now >= direct.degraded_until:
                helpers = []
            elif direct.degraded_until <= now and state.prefer_direct(helper, now, media):
                helpers = []
        return helpers, direct

    def observe(self, route, media):
        return Observation(route, media, self._clock)
