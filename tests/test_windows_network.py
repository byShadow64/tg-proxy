"""Synthetic Windows network transitions and isolated loopback sessions."""
import asyncio
import json
import threading
import time
from collections import deque
from contextlib import contextmanager
from queue import Empty
from unittest.mock import AsyncMock, Mock, call, patch

import pytest
from proxy import tg_ws_proxy as server
from proxy.config import ProxyConfig
from proxy.pool import _CfWorkerPool, _WsPool
from proxy.raw_websocket import WsHandshakeError
from utils import windows_engine, windows_network as network


def test_observer_coalesces_bursts_filters_noise_and_distinguishes_reconnect():
    sample = (1, 2, 3)
    observed, events = [], []
    ready, refresh = threading.Event(), threading.Event()

    def route(_):
        observed.append(sample)
        ready.set()
        return observed[-1]

    def changed(*transition):
        events.append(transition)
        refresh.set()

    @contextmanager
    def subscribe(signal):
        signals.append(signal)
        try:
            yield None
        finally:
            released.set()

    signals, released = [], threading.Event()
    with (patch.object(network, 'sys', Mock(platform='win32')),
          patch.object(network, '_notifications', subscribe),
          patch.object(network, '_route', route),
          patch.object(network, '_SETTLE', .015)):
        stop = network._watch_network(changed)
        try:
            assert ready.wait(1)
            signal, = signals
            ready.clear()
            for _ in range(20):
                signal(False)
            assert ready.wait(1)
            assert len(observed) == 2 and not events
            signal(True)
            signal(False)
            assert refresh.wait(1)
            assert events == [(True, False)]
            for sample, expected in (((1, 2, 4), (True, False)),  # gateway only
                                     (None, (False, False)),     # loss
                                     ((2, 5, 6), (True, True)),  # different interface
                                     ((2, 7, 6), (True, True))):  # different source
                refresh.clear()
                signal(False)
                assert refresh.wait(1)
                assert events[-1] == expected
            assert len(events) == 5
            ready.clear()
            sample = network._UNKNOWN
            signal(False)
            assert ready.wait(1)
            assert len(events) == 5
            signal(True)
        finally:
            stop()
        signal(True)
        assert released.is_set()
        assert len(events) == 5


@pytest.mark.parametrize('initial, resumed, final, expected', [
    (network._UNKNOWN, False, (1, 2, 3), (True, False)),
    ((1, 2, 3), True, (1, 2, 3), (True, False)),
    ((1, 2, 3), False, (2, 5, 6), (True, True)),
    ((1, 2, 3), True, None, (False, False)),
])
def test_inconclusive_route_recovers_without_second_notification(initial, resumed, final, expected):
    observed = []

    def changed(*args):
        observed.append(args)
        observer.stop()

    observer = network._Observer(changed)
    if initial is not network._UNKNOWN:
        observer.signal(resumed)
        observer.deadline = 0
    with (patch.object(network, '_RETRY_DELAYS', (0, 0, 0)),
          patch.object(network, '_route', side_effect=[initial, network._UNKNOWN, final]) as sample):
        thread = threading.Thread(target=observer._listen, args=(None,), daemon=True)
        thread.start()
        thread.join(1)
        observer.stop()
        thread.join(1)
        assert observed == [expected]
        assert sample.call_count == 3


def test_wake_can_report_loss_then_recover_even_without_a_second_signal():
    observed = []

    def changed(online, replaced):
        observed.append((online, replaced))
        if online:
            observer.stop()

    observer = network._Observer(changed)
    with (patch.object(network, '_RETRY_DELAYS', (0, 0, 0)),
          patch.object(network, '_SETTLE', 0),
          patch.object(network, '_route', side_effect=[(1, 2, 3), None, None, (2, 3, 4)])):
        observer.signal(True)
        thread = threading.Thread(target=observer._listen, args=(None,), daemon=True)
        thread.start()
        thread.join(1)
        observer.stop()
        thread.join(1)
        assert observed == [(False, False), (True, True)]


def test_route_retries_are_bounded_and_stop_interrupts_wait():
    observer = network._Observer(Mock())
    waiting = threading.Event()
    waits = []
    original = observer.wake.wait_for

    def wait_for(predicate, timeout=None):
        waits.append(timeout)
        if timeout is None:
            waiting.set()
        return original(predicate, timeout)

    with (patch.object(network, '_RETRY_DELAYS', (0, 0, 0)),
          patch.object(observer.wake, 'wait_for', wait_for),
          patch.object(network, '_route', return_value=network._UNKNOWN) as sample):
        thread = threading.Thread(target=observer._listen, args=(None,), daemon=True)
        thread.start()
        try:
            assert waiting.wait(1)
            assert waits == [0, 0, 0, None]
            assert sample.call_count == 4
            observer.changed.assert_not_called()
        finally:
            observer.stop()
            thread.join(1)
        assert not thread.is_alive()


def test_continuous_notifications_cannot_defer_refresh_forever():
    observer = network._Observer(Mock())
    with patch.object(network, 'time') as clock:
        for i in range(100):
            clock.monotonic.return_value = i * .03
            observer.signal(i == 0)
    assert observer.deadline == network._MAX_SETTLE
    assert observer.resumed


def test_notifications_can_be_unavailable_without_affecting_proxy():
    changed = Mock()
    with (patch.object(network, 'sys', Mock(platform='win32')),
          patch.object(network, '_notifications', side_effect=PermissionError())):
        network._watch_network(changed)()
    with (patch.object(network, 'sys', Mock(platform='linux')),
          patch.object(network, '_notifications') as subscribe):
        network._watch_network(changed)()
        subscribe.assert_not_called()
    changed.assert_not_called()


def test_win32_registration_cancels_only_owned_handles_and_keeps_resume_distinct():
    # Use local ctypes callbacks with stub DLLs. Never touch real adapters.
    import ctypes

    ip, power, signal = Mock(), Mock(), Mock()

    def register(family, callback, context, initial, result):
        assert not initial
        result._obj.value = 101
        callback(None, None, 1)
        return 0

    def register_power(flags, subscription, result):
        assert flags == 2
        result._obj.value = 102
        callback = callback_type(ctypes.c_uint32, ctypes.c_void_p, ctypes.c_uint32,
                                 ctypes.c_void_p)(subscription._obj.callback)
        for event in (4, 18, 7):
            assert callback(None, event, None) == 0
        return 0

    callback_type = getattr(ctypes, 'WINFUNCTYPE', ctypes.CFUNCTYPE)
    ip.NotifyRouteChange2.side_effect = register
    ip.NotifyIpInterfaceChange.return_value = ip.NotifyUnicastIpAddressChange.return_value = 5
    power.PowerRegisterSuspendResumeNotification.side_effect = register_power
    ip.CancelMibChangeNotify2.return_value = power.PowerUnregisterSuspendResumeNotification.return_value = 0
    with (patch.object(ctypes, 'WinDLL', side_effect=[ip, power], create=True),
          patch.object(ctypes, 'WINFUNCTYPE', callback_type, create=True),
          pytest.raises(RuntimeError, match='interrupted'),
          network._notifications(signal)):
        raise RuntimeError('interrupted')
    assert signal.call_args_list == [call(False), call(True)]
    assert ip.CancelMibChangeNotify2.call_args.args[0].value == 101
    assert power.PowerUnregisterSuspendResumeNotification.call_args.args[0].value == 102
    ip.CancelMibChangeNotify2.assert_called_once()


def test_windows_route_snapshot_ignores_metrics_and_distinguishes_permission_errors():
    import ctypes
    import socket

    assert ctypes.sizeof(network._Route) == 104
    assert ctypes.sizeof(network._Address) == 28

    def lookup(_, __, ___, destination, flags, row, source):
        assert destination._obj.family == socket.AF_INET
        source._obj.family = socket.AF_INET
        source._obj.ip = 23
        row._obj.luid, row._obj.hop.ip = 123456789123, 42
        return 0

    ip = Mock()
    ip.GetBestRoute2.side_effect = lookup
    with patch.object(socket, 'socket', side_effect=AssertionError('unexpected network probe')):
        assert network._route(ip) == (123456789123, 23, 42)
        ip.GetBestRoute2.side_effect = [5, 1231]
        assert network._route(ip) is network._UNKNOWN
        assert network._route(ip) is None


def test_python_listener_refreshes_idle_sockets_and_preserves_sessions_and_rate_limits():
    async def exercise():
        config = ProxyConfig(host='127.0.0.1', port=0, secret='a' * 32,
                             dc_redirects={}, pool_size=0, fallback_cfproxy=False,
                             cfproxy_h2_media=False, helper_mode='tls-pin', helper_auto=True)
        stop, bound = asyncio.Event(), asyncio.Event()
        listener = Mock(sockets=[], wait_closed=AsyncMock())
        direct, workers = _WsPool(), _CfWorkerPool()
        accepted = []

        async def start(connect, *args):
            accepted.append(connect)
            return listener

        async def handle(*args, **kwargs):
            await asyncio.Future()

        def watch(callback):
            bound.set()
            return unwatch

        unwatch = Mock()
        with (patch.object(server, 'proxy_config', config),
              patch.object(server, 'ws_pool', direct),
              patch.object(server, 'cf_worker_pool', workers),
              patch.object(server, 'reset_tcp_backoff') as reset,
              patch.object(server, '_handle_client', side_effect=handle) as client,
              patch.object(server, '_watch_network', side_effect=watch, create=True) as watcher,
              patch.object(direct, 'warmup') as warm,
              patch.object(workers, 'warmup') as warm_worker,
              patch.object(asyncio, 'start_server', side_effect=start) as bind):
            running = asyncio.create_task(server._run(stop))
            try:
                await asyncio.sleep(0)
                assert bound.is_set(), 'listener did not subscribe to route changes'
                notify = watcher.call_args.args[0]
                accepted[0](Mock(), Mock(get_extra_info=Mock(return_value=None)))
                await asyncio.sleep(0)
                previous_routes = client.call_args.kwargs['helper_routes']
                assert previous_routes is not None
                first, = server._client_tasks
                one, two = Mock(), Mock()
                direct._idle[(2, False, False)] = deque([(one, time.monotonic())])
                workers._idle[2] = deque([(two, time.monotonic(), 'worker.example')])
                workers._backoff.failure(('worker.example', True), WsHandshakeError(429, ''))
                direct._refill_failures[(2, False, False)] = 5
                notify(False, False)
                await asyncio.sleep(0)
                one.writer.close.assert_called_once()
                two.writer.close.assert_called_once()
                assert not direct._refill_failures
                assert not workers.available_domains(['worker.example'], secure=True)
                assert warm.await_count == warm_worker.await_count == 1
                notify(True, True)
                await asyncio.sleep(0)
                await asyncio.sleep(0)
                accepted[0](Mock(), Mock(get_extra_info=Mock(return_value=None)))
                await asyncio.sleep(0)
                assert client.call_args.kwargs['helper_routes'] is not previous_routes
                assert warm.await_count == warm_worker.await_count == 2
                assert not first.done() and first in server._client_tasks
                assert reset.call_count >= 2
                listener.close.assert_not_called()
                bind.assert_awaited_once()
            finally:
                stop.set()
                await asyncio.wait_for(running, 1)
            unwatch.assert_called_once()
            notify(True, True)
            await asyncio.sleep(0)
            assert warm.await_count == warm_worker.await_count == 2
            assert not server._client_tasks

    asyncio.run(exercise())


@pytest.mark.parametrize('worker', [False, True])
def test_stop_waits_for_dial_cancelled_by_earlier_route_change(worker):
    async def exercise():
        from proxy.config import proxy_config

        pool = _CfWorkerPool() if worker else _WsPool()
        started, cancelling, finish = asyncio.Event(), asyncio.Event(), asyncio.Event()
        old = Mock(close=AsyncMock())

        async def late_success(*args):
            started.set()
            try:
                await asyncio.Future()
            except asyncio.CancelledError:
                cancelling.set()
                await finish.wait()
                return (old, 'worker.example') if worker else old

        with (patch.object(proxy_config, 'pool_size', 1),
              patch.object(pool, '_connect_one', side_effect=late_success)):
            pool._schedule_refill(2 if worker else (2, False, False), '149.154.167.51', ['worker.example'])
            await asyncio.wait_for(started.wait(), 1)
            pool.reset()
            await asyncio.wait_for(cancelling.wait(), 1)
            close = asyncio.create_task(pool.close())
            await asyncio.sleep(0)
            assert not close.done()
            finish.set()
            await asyncio.wait_for(close, 1)
            old.close.assert_awaited_once()
            assert not pool._idle and not pool._refilling and not pool._retiring

    asyncio.run(exercise())


def test_hundred_route_and_resume_cycles_preserve_loopback_port_and_active_session():
    async def exercise():
        config = ProxyConfig(host='127.0.0.1', port=0, secret='a' * 32,
                             dc_redirects={}, pool_size=0, fallback_cfproxy=False,
                             cfproxy_h2_media=False)
        stop, listening = asyncio.Event(), asyncio.Event()
        callbacks = []

        def watch(notify):
            callbacks.append(notify)
            listening.set()
            return Mock()

        async def echo(reader, writer, *_args, **_kwargs):
            try:
                while data := await reader.read(1024):
                    writer.write(data)
                    await writer.drain()
            finally:
                writer.close()

        direct, workers = _WsPool(), _CfWorkerPool()
        with (patch.object(server, 'proxy_config', config),
              patch.object(server, 'ws_pool', direct),
              patch.object(server, 'cf_worker_pool', workers),
              patch.object(direct, 'warmup') as warm,
              patch.object(workers, 'warmup'),
              patch.object(server, '_handle_client', side_effect=echo) as client,
              patch.object(server, '_watch_network', side_effect=watch)):
            running = asyncio.create_task(server._run(stop))
            writer = None
            try:
                await asyncio.wait_for(listening.wait(), 2)
                listener = server._server_instance
                address = listener.sockets[0].getsockname()
                reader, writer = await asyncio.open_connection(*address)
                for i in range(100):
                    if i % 2:
                        callbacks[0](False, False)
                    callbacks[0](True, False)
                    writer.write(bytes([i]))
                    await writer.drain()
                    assert await reader.readexactly(1) == bytes([i])
                    assert server._server_instance is listener
                    assert listener.sockets[0].getsockname() == address
                assert warm.await_count == 101
                client.assert_awaited_once()
            finally:
                if writer is not None:
                    writer.close()
                    await writer.wait_closed()
                stop.set()
                await asyncio.wait_for(running, 2)

    asyncio.run(asyncio.wait_for(exercise(), 8))


def test_native_monitor_serializes_network_changed_after_stats_and_consumes_ack():
    engine = windows_engine.WindowsEngine(None, None, '127.0.0.1:1443', Mock())
    process, messages, stop, closed = Mock(), Mock(), threading.Event(), threading.Event()
    process.poll.return_value = None
    unregister = Mock()
    sent = []

    def watch(callback):
        nonlocal notify
        notify = callback
        return unregister

    def send(_, frame):
        sent.append(json.loads(frame)['command'])
        if sent == ['stats']:
            notify(True, False)   # resume, no network replacement
            notify(False, False)  # temporary loss
            notify(True, True)
            notify(True, True)

    def frames():
        yield dict(event='ready', address=engine.address)
        yield Empty()
        yield dict(event='stats', ready=True)
        yield Empty()
        yield dict(event='network_changed')
        stop.set()
        yield Empty()

    notify = Mock()
    with (patch.object(windows_engine, '_watch_network', side_effect=watch, create=True),
          patch.object(windows_engine, '_STATS_INTERVAL', 0),
          patch.object(engine, '_send', side_effect=send),
          patch.object(engine, '_apply_stats') as stats):
        messages.get.side_effect = frames()
        engine._monitor(process, messages, closed, stop, {})
        assert sent == ['stats', 'network_changed']
        stats.assert_called_once()
        unregister.assert_called_once()
