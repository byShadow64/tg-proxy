"""Passive Windows route notifications, scoped to a single proxy worker."""
import ctypes
import logging
import socket
import sys
import threading
import time
from contextlib import ExitStack, contextmanager

from proxy.utils import DC_DEFAULT_IPS

_SETTLE = 0.75
_MAX_SETTLE = 3.0
_RETRY_DELAYS = (0.5, 1.5, 4.0)
_UNKNOWN = object()
_log = logging.getLogger('tg-mtproto-proxy')


class _Address(ctypes.Structure):
    # SOCKADDR_INET is a 28-byte union. Only its IPv4 fields are used.
    _fields_ = [('family', ctypes.c_uint16), ('port', ctypes.c_uint16),
                ('ip', ctypes.c_uint32), ('unused', ctypes.c_uint8 * 20)]


class _Route(ctypes.Structure):
    # MIB_IPFORWARD_ROW2, including the aligned IP_ADDRESS_PREFIX and
    # trailing metric/lifetime fields written by GetBestRoute2.
    _fields_ = [('luid', ctypes.c_uint64), ('index', ctypes.c_uint32),
                ('prefix', ctypes.c_uint32 * 8), ('hop', _Address),
                ('metrics', ctypes.c_uint32 * 8)]


def _route(ip):
    # Look up the route Windows would use for a Telegram DC. No socket,
    # packet, address log or persistent adapter identifier.
    dst = _Address(socket.AF_INET, 0, int.from_bytes(socket.inet_aton(DC_DEFAULT_IPS[2]), 'little'))
    row, src = _Route(), _Address()
    status = ip.GetBestRoute2(None, 0, None, ctypes.byref(dst), 0,
                              ctypes.byref(row), ctypes.byref(src))
    if status in (232, 1168, 1231, 1232):  # no data, not found, unreachable
        return None
    if status or src.family != socket.AF_INET or not src.ip:
        return _UNKNOWN
    return row.luid, src.ip, row.hop.ip


class _PowerSubscription(ctypes.Structure):
    _fields_ = [('callback', ctypes.c_void_p), ('context', ctypes.c_void_p)]


_retained_callbacks = []


def _unregister(cancel, handle, callback):
    try:
        if cancel(handle) == 0:
            return
    except OSError:
        pass
    # A failed cancellation means Windows may still call this C function.
    # Keep it alive, detached from the stopped proxy and its event loop.
    _retained_callbacks.append(callback)


@contextmanager
def _notifications(signal):
    ip = ctypes.WinDLL('iphlpapi.dll', winmode=0x800)  # LOAD_LIBRARY_SEARCH_SYSTEM32
    pointer = ctypes.c_void_p
    ip.GetBestRoute2.argtypes = (pointer, ctypes.c_uint32, pointer, ctypes.POINTER(_Address),
                                 ctypes.c_uint32, ctypes.POINTER(_Route), ctypes.POINTER(_Address))
    cancel = ip.CancelMibChangeNotify2
    cancel.argtypes = (pointer,)
    callback = ctypes.WINFUNCTYPE(None, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_int)(
        lambda *_: signal(False))
    with ExitStack() as cleanup:
        for name in ('NotifyRouteChange2', 'NotifyIpInterfaceChange',
                     'NotifyUnicastIpAddressChange'):
            handle = ctypes.c_void_p()
            register = getattr(ip, name)
            register.argtypes = (ctypes.c_uint16, type(callback), pointer, ctypes.c_ubyte,
                                 ctypes.POINTER(pointer))
            if not register(socket.AF_INET, callback, None, False, ctypes.byref(handle)):
                cleanup.callback(_unregister, cancel, handle, callback)

        def power_event(_, event, data):
            if event == 18:  # PBT_APMRESUMEAUTOMATIC, issued once per wake
                signal(True)
            return 0

        try:
            power = ctypes.WinDLL('powrprof.dll', winmode=0x800)
            unregister = power.PowerUnregisterSuspendResumeNotification
            unregister.argtypes = (pointer,)
            power.PowerRegisterSuspendResumeNotification.argtypes = (
                ctypes.c_uint32, ctypes.POINTER(_PowerSubscription), ctypes.POINTER(pointer))
            resume = ctypes.WINFUNCTYPE(ctypes.c_uint32, ctypes.c_void_p, ctypes.c_uint32,
                                        ctypes.c_void_p)(power_event)
            subscription = _PowerSubscription(ctypes.cast(resume, ctypes.c_void_p), None)
            handle = ctypes.c_void_p()
            if not power.PowerRegisterSuspendResumeNotification(
                    2, ctypes.byref(subscription), ctypes.byref(handle)):  # DEVICE_NOTIFY_CALLBACK
                cleanup.callback(_unregister, unregister, handle, (resume, subscription))
        except (AttributeError, OSError):
            pass
        yield ip


class _Observer:
    def __init__(self, changed):
        self.changed = changed
        self.wake = threading.Condition()
        self.deadline = None
        self.resumed = False

    def signal(self, resumed):
        with self.wake:
            if self.changed is None:
                return
            now = time.monotonic()
            if self.deadline is None:
                # Only the first hint wakes the thread. Later hints extend
                # its deadline, up to a fixed limit even on noisy adapters.
                self.limit = now + _MAX_SETTLE
                self.wake.notify()
            self.deadline = min(now + _SETTLE, self.limit)
            self.resumed |= resumed

    def run(self):
        try:
            with _notifications(self.signal) as ip:
                self._listen(ip)
        except (AttributeError, OSError, RuntimeError, ctypes.ArgumentError):
            _log.debug('Windows network notification unavailable')

    def _listen(self, ip):
        previous = _route(ip)
        last_online = previous if previous is not _UNKNOWN else None
        retries = iter(_RETRY_DELAYS if previous is _UNKNOWN or previous is None else ())
        resumed = False
        while True:
            with self.wake:
                if self.deadline is None:
                    # The IP stack may not have a source address yet after
                    # wake. Retry only unresolved or absent routes. A fresh
                    # signal or Stop always interrupts the wait.
                    self.wake.wait_for(lambda: self.changed is None or self.deadline is not None,
                                       timeout=next(retries, None))
                if self.changed is None:
                    return
                if self.deadline is not None:
                    remaining = self.deadline - time.monotonic()
                    if remaining > 0:
                        self.wake.wait(remaining)
                        continue
                    self.deadline = None
                    resumed |= self.resumed
                    self.resumed = False
                    retries = iter(_RETRY_DELAYS)
            current = _route(ip)
            if current is _UNKNOWN:
                continue
            if current is not None:
                retries = iter(())
            if resumed or current != previous:
                # The native command retires live sessions. Only a change of
                # selected interface/source justifies it, never a gateway
                # update, transient loss or wake on the same connection.
                replaced = (last_online is not None and current is not None
                            and last_online[:2] != current[:2])
                with self.wake:
                    if self.changed is not None:
                        self.changed(current is not None, replaced)
            resumed = False
            previous = current
            if current is not None:
                last_online = current

    def stop(self):
        with self.wake:
            self.changed = None
            self.wake.notify()


def _watch_network(changed):
    if sys.platform != 'win32':
        return lambda: None
    observer = _Observer(changed)
    thread = threading.Thread(target=observer.run, name='proxy-route-events', daemon=True)
    try:
        thread.start()
    except RuntimeError:
        return lambda: None

    def stop():
        observer.stop()
        thread.join(timeout=1)

    return stop
