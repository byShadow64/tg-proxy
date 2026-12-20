from __future__ import annotations

import os
import sys
import time
import struct
import asyncio
import hashlib
import argparse
import logging
import socket as _socket

from typing import Optional, Set, Tuple


if __name__ == '__main__' and (__package__ is None or __package__ == ''):
    _repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    if _repo_root not in sys.path:
        sys.path.insert(0, _repo_root)
    __package__ = 'proxy'

from utils.windows_network import _watch_network
from .utils import *
from .stats import stats
from .config import (proxy_config, parse_dc_ip_list, start_cfproxy_domain_refresh,
                     stop_cfproxy_domain_refresh, coerce_domain_list, resource_value)
from .bridge import (MsgSplitter, CryptoCtx, do_fallback, bridge_ws_reencrypt,
                     reset_cf_backoff, reset_tcp_backoff, send_relay_init)
from .raw_websocket import set_sock_opts
from .fake_tls import verify_client_hello, build_server_hello, FakeTlsStream, TLS_RECORD_HANDSHAKE
from .balancer import balancer
from .pool import ws_pool, cf_worker_pool
from .helper_conn import HelperConnection
from .helper_routes import HelperRoutes
from .cf_h2 import CfH2Pool
from .network_debug import log_ws_flow
from .event_loop import install_self_pipe_guard
from ._aes import Cipher, algorithms, modes


log = logging.getLogger('tg-mtproto-proxy')

LISTENER_CHECK_INTERVAL = 5.0
LISTENER_RESTART_DELAY = 1.0
CLIENT_INIT_TIMEOUT = 10.0
RELAY_INIT_TIMEOUT = 10.0
AUTO_HELPER_TIMEOUT = 8.0
MAX_CLIENT_CONNECTIONS = 256
MAX_CLIENT_CONNECTIONS_PER_IP = 64
cf_h2_pool: Optional[CfH2Pool] = None


def _try_handshake(handshake: bytes, secret: bytes) -> Optional[Tuple[int, bool, bytes, bytes]]:
    if len(handshake) != HANDSHAKE_LEN:
        return None

    dec_prekey_and_iv = handshake[SKIP_LEN:SKIP_LEN + PREKEY_LEN + IV_LEN]
    dec_prekey = dec_prekey_and_iv[:PREKEY_LEN]
    dec_iv = dec_prekey_and_iv[PREKEY_LEN:]

    dec_key = hashlib.sha256(dec_prekey + secret).digest()

    dec_iv_int = int.from_bytes(dec_iv, 'big')
    decryptor = Cipher(
        algorithms.AES(dec_key), modes.CTR(dec_iv_int.to_bytes(16, 'big'))
    ).encryptor()
    decrypted = decryptor.update(handshake)

    proto_tag = decrypted[PROTO_TAG_POS:PROTO_TAG_POS + 4]
    if proto_tag not in (PROTO_TAG_ABRIDGED, PROTO_TAG_INTERMEDIATE,
                         PROTO_TAG_SECURE):
        return None

    dc_idx = int.from_bytes(
        decrypted[DC_IDX_POS:DC_IDX_POS + 2], 'little', signed=True)

    dc_id = abs(dc_idx)
    is_media = dc_idx < 0

    return dc_id, is_media, proto_tag, dec_prekey_and_iv


def _generate_relay_init(proto_tag: bytes, dc_idx: int) -> bytes:
    while True:
        rnd = bytearray(os.urandom(HANDSHAKE_LEN))
        if rnd[0] in RESERVED_FIRST_BYTES:
            continue
        if bytes(rnd[:4]) in RESERVED_STARTS:
            continue
        if rnd[4:8] == RESERVED_CONTINUE:
            continue
        break

    rnd_bytes = bytes(rnd)

    enc_key = rnd_bytes[SKIP_LEN:SKIP_LEN + PREKEY_LEN]
    enc_iv = rnd_bytes[SKIP_LEN + PREKEY_LEN:SKIP_LEN + PREKEY_LEN + IV_LEN]

    encryptor = Cipher(
        algorithms.AES(enc_key), modes.CTR(enc_iv)
    ).encryptor()

    dc_bytes = struct.pack('<h', dc_idx)
    tail_plain = proto_tag + dc_bytes + os.urandom(2)

    encrypted_full = encryptor.update(rnd_bytes)
    keystream_tail = bytes(
        encrypted_full[i] ^ rnd_bytes[i] for i in range(56, 64))
    encrypted_tail = bytes(
        tail_plain[i] ^ keystream_tail[i] for i in range(8))

    result = bytearray(rnd_bytes)
    result[PROTO_TAG_POS:HANDSHAKE_LEN] = encrypted_tail
    return bytes(result)





async def _read_client_init(reader, writer, secret, label, masking):
    # Match the native listener's single budget for the client handshake.
    # Optional headers and replies must not renew it or hold a slot forever.
    async with asyncio.timeout(CLIENT_INIT_TIMEOUT):
        return await _read_client_preface(reader, writer, secret, label, masking)


async def _read_client_preface(reader, writer, secret, label, masking):
    if proxy_config.proxy_protocol:
        try:
            pp_line = await reader.readline()
        except asyncio.IncompleteReadError:
            log.debug("[%s] disconnected during PROXY header", label)
            return None
        pp_text = pp_line.decode('ascii', errors='replace').strip()
        if pp_text.startswith('PROXY '):
            parts = pp_text.split()
            if len(parts) >= 6:
                label = f"{parts[2]}:{parts[4]}"
            log.debug("[%s] PROXY protocol: %s", label, pp_text)
        else:
            log.debug("[%s] expected PROXY header, got: %r", label,
                      pp_text[:60])

    try:
        first_byte = await reader.readexactly(1)
    except asyncio.IncompleteReadError:
        log.debug("[%s] client disconnected before handshake", label)
        return None

    if first_byte[0] == TLS_RECORD_HANDSHAKE and masking:
        try:
            hdr_rest = await reader.readexactly(4)
        except asyncio.IncompleteReadError:
            log.debug("[%s] incomplete TLS record header", label)
            return None

        tls_header = first_byte + hdr_rest
        record_len = struct.unpack('>H', tls_header[3:5])[0]

        try:
            record_body = await reader.readexactly(record_len)
        except asyncio.IncompleteReadError:
            log.debug("[%s] incomplete TLS record body", label)
            return None

        client_hello = tls_header + record_body

        tls_result = verify_client_hello(client_hello, secret)

        if tls_result is None:
            # Authentication failure must not turn this listener into a raw
            # relay to the camouflage host. Valid Fake TLS clients continue
            # below; unauthenticated probes are closed without upstream I/O.
            stats.connections_bad += 1
            log.debug("[%s] Fake TLS verify failed (size=%d rec=%d); rejected",
                      label, len(client_hello), record_len)
            return None

        client_random, session_id, ts = tls_result
        log.debug("[%s] Fake TLS handshake ok (ts=%d)", label, ts)

        server_hello = build_server_hello(secret, client_random, session_id)
        writer.write(server_hello)
        await writer.drain()

        tls_stream = FakeTlsStream(reader, writer)

        try:
            handshake = await tls_stream.readexactly(HANDSHAKE_LEN)
        except asyncio.IncompleteReadError:
            log.debug("[%s] incomplete obfs2 init inside TLS", label)
            return None

        return handshake, tls_stream, tls_stream, label

    elif masking:
        log.debug("[%s] non-TLS byte 0x%02X -> HTTP redirect", label,
                  first_byte[0])
        redirect = (
            f"HTTP/1.1 301 Moved Permanently\r\n"
            f"Location: https://{masking}/\r\n"
            f"Content-Length: 0\r\n"
            f"Connection: close\r\n\r\n"
        ).encode()
        writer.write(redirect)
        await writer.drain()
        return None

    else:
        try:
            rest = await reader.readexactly(HANDSHAKE_LEN - 1)
        except asyncio.IncompleteReadError:
            log.debug("[%s] client disconnected before handshake", label)
            return None
        return first_byte + rest, reader, writer, label


def _build_crypto_ctx(client_dec_prekey_iv, secret, relay_init):
    # key = SHA256(prekey + secret), iv from handshake
    # "dec" = decrypt data from client; "enc" = encrypt data to client
    clt_dec_prekey = client_dec_prekey_iv[:PREKEY_LEN]
    clt_dec_iv = client_dec_prekey_iv[PREKEY_LEN:]
    clt_dec_key = hashlib.sha256(clt_dec_prekey + secret).digest()

    clt_enc_prekey_iv = client_dec_prekey_iv[::-1]
    clt_enc_key = hashlib.sha256(
        clt_enc_prekey_iv[:PREKEY_LEN] + secret).digest()
    clt_enc_iv = clt_enc_prekey_iv[PREKEY_LEN:]

    clt_decryptor = Cipher(
        algorithms.AES(clt_dec_key), modes.CTR(clt_dec_iv)
    ).encryptor()
    clt_encryptor = Cipher(
        algorithms.AES(clt_enc_key), modes.CTR(clt_enc_iv)
    ).encryptor()

    # fast-forward client decryptor past the 64-byte init
    clt_decryptor.update(ZERO_64)

    # relay side: standard obfuscation (no secret hash, raw key)
    relay_enc_key = relay_init[SKIP_LEN:SKIP_LEN + PREKEY_LEN]
    relay_enc_iv = relay_init[SKIP_LEN + PREKEY_LEN:
                              SKIP_LEN + PREKEY_LEN + IV_LEN]

    relay_dec_prekey_iv = relay_init[SKIP_LEN:
                                     SKIP_LEN + PREKEY_LEN + IV_LEN][::-1]
    relay_dec_key = relay_dec_prekey_iv[:KEY_LEN]
    relay_dec_iv = relay_dec_prekey_iv[KEY_LEN:]

    tg_encryptor = Cipher(
        algorithms.AES(relay_enc_key), modes.CTR(relay_enc_iv)
    ).encryptor()
    tg_decryptor = Cipher(
        algorithms.AES(relay_dec_key), modes.CTR(relay_dec_iv)
    ).encryptor()

    tg_encryptor.update(ZERO_64)

    return CryptoCtx(clt_decryptor, clt_encryptor, tg_encryptor, tg_decryptor)


async def _open_helper(mode, domain, backup):
    if backup:
        # The reserve is always registered separately. Never forward private
        # credentials, or reuse another endpoint's port or certificate pin.
        return await HelperConnection.connect_registered(proxy_config.helper_backup, domain)
    if mode == "tls-pin":
        if proxy_config.helper_registry:
            return await HelperConnection.connect_registered(proxy_config.helper_host, domain)
        return await HelperConnection.connect_v2(
            proxy_config.helper_host, proxy_config.helper_port,
            proxy_config.helper_fingerprint, proxy_config.helper_token, domain)
    return await HelperConnection.connect_legacy(
        proxy_config.helper_host, proxy_config.helper_port, domain)


async def _handle_client(reader, writer, secret: bytes, *, client_allowed=None, helper_routes=None):
    stats.connections_total += 1
    stats.connections_active += 1
    peer = writer.get_extra_info('peername')
    label = f"{peer[0]}:{peer[1]}" if peer else "?"

    try:
        if client_allowed is not None and not await client_allowed(peer, writer.get_extra_info('sockname')):
            stats.connections_bad += 1
            log.debug("Local client is not the selected application")
            return
        set_sock_opts(writer.transport, proxy_config.buffer_size)
        init = await _read_client_init(
            reader, writer, secret, label, proxy_config.fake_tls_domain)
        if init is None:
            return

        handshake, clt_reader, clt_writer, label = init

        result = _try_handshake(handshake, secret)
        if result is None:
            stats.connections_bad += 1
            log.warning("[%s] bad handshake (wrong secret or proto)", label)
            return

        dc, is_media, proto_tag, client_dec_prekey_iv = result

        is_test_dc = proxy_config.force_test_dc or dc >= 10000
        if dc >= 10000:
            log.info("[%s] test DC%d -> DC%d", label, dc, dc - 10000)
            dc -= 10000

        # Validate before constructing a hostname or touching any helper,
        # pool, or fallback. Test DCs have their own smaller route catalog.
        allowed_dcs = DC_TEST_IPS if is_test_dc else DC_DEFAULT_IPS
        if dc not in allowed_dcs:
            stats.connections_bad += 1
            log.warning("[%s] unsupported %sDC%d; rejected", label,
                        "test " if is_test_dc else "", dc)
            return

        if proto_tag == PROTO_TAG_ABRIDGED:
            proto_int = PROTO_ABRIDGED_INT
        elif proto_tag == PROTO_TAG_INTERMEDIATE:
            proto_int = PROTO_INTERMEDIATE_INT
        else:
            proto_int = PROTO_PADDED_INTERMEDIATE_INT

        dc_idx = -dc if is_media else dc

        log.debug("[%s] handshake ok: DC%d%s proto=0x%08X",
                  label, dc, ' media' if is_media else '', proto_int)

        relay_init = _generate_relay_init(proto_tag, dc_idx)
        ctx = _build_crypto_ctx(client_dec_prekey_iv, secret, relay_init)

        media_tag = " media" if is_media else ""
        ws = None
        route = "WebSocket"
        observation = None
        helper_mode = proxy_config.helper_mode
        if (helper_mode in ("tls-pin", "legacy") and proxy_config.helper_host
                and not is_test_dc):
            from .utils import ws_domains
            route_domain = ws_domains(dc, is_media)[0]
            candidates = [(False, None)]
            automatic = helper_routes is not None and helper_mode == "tls-pin"
            if automatic:
                candidates, direct = helper_routes.select(dc, is_media, bool(proxy_config.helper_backup))
                deadline = asyncio.get_running_loop().time() + AUTO_HELPER_TIMEOUT
            for index, (backup, candidate) in enumerate(candidates):
                try:
                    if automatic:
                        remaining = deadline - asyncio.get_running_loop().time()
                        if remaining <= 0:
                            break
                        observation = helper_routes.observe(candidate, is_media)
                        async with asyncio.timeout(remaining / (len(candidates) - index)):
                            ws = await _open_helper(helper_mode, route_domain, backup)
                    else:
                        ws = await _open_helper(helper_mode, route_domain, False)
                except Exception as exc:
                    if automatic and is_media and (reader.at_eof() or reader.exception()):
                        # A seek can abandon the socket during discovery. Do not
                        # spend a second setup slot or blame the upstream for it.
                        return
                    if observation is not None:
                        observation.failed()
                    log.warning("[%s] %s helper connection failed (%s)",
                                label, "backup" if backup else helper_mode, type(exc).__name__)
                    continue
                if automatic and is_media and (reader.at_eof() or reader.exception()):
                    await ws.close()
                    return
                stats.connections_helper = getattr(stats, "connections_helper", 0) + 1
                route = "Helper"
                log.info("[%s] DC%d%s -> helper (%s)",
                         label, dc, media_tag, "backup" if backup else helper_mode)
                break
            if automatic and ws is None:
                observation = helper_routes.observe(direct, is_media)
            if observation is not None:
                ctx.observation = observation
        if ws is None:
            ws = await ws_pool.get(dc, is_media, is_test_dc=is_test_dc)
        if ws is None:
            log.info("[%s] DC%d%s WS pool unavailable -> fallback",
                     label, dc, media_tag)
            splitter_fb = None
            try:
                splitter_fb = MsgSplitter(proto_int)
            except Exception:
                pass
            try:
                ok = await do_fallback(
                    clt_reader, clt_writer, relay_init, label,
                    dc, is_test_dc, is_media, media_tag,
                    ctx, splitter=splitter_fb, h2_pool=cf_h2_pool, proto_tag=proto_tag)
            except Exception:
                if observation is not None:
                    observation.failed()
                raise
            if ok:
                log.info("[%s] DC%d%s fallback closed", label, dc, media_tag)
            else:
                if observation is not None:
                    observation.failed()
                log.warning("[%s] DC%d%s no fallback available", label, dc, media_tag)
            return

        if route == "WebSocket":
            log.info("[%s] DC%d%s -> WS pool hit", label, dc, media_tag)
            stats.connections_ws += 1

        splitter = None
        try:
            splitter = MsgSplitter(proto_int)
            log.debug("[%s] MsgSplitter activated for proto 0x%08X",
                      label, proto_int)
        except Exception:
            pass

        try:
            await send_relay_init(ws, relay_init, RELAY_INIT_TIMEOUT)
        except Exception:
            if observation is not None:
                observation.failed()
            raise

        await bridge_ws_reencrypt(clt_reader, clt_writer, ws, label, ctx,
                                   dc=dc, is_media=is_media,
                                   splitter=splitter, route=route)

    except asyncio.TimeoutError:
        log.warning("[%s] timeout during handshake", label)
    except asyncio.IncompleteReadError:
        log.debug("[%s] client disconnected", label)
    except asyncio.CancelledError:
        log.debug("[%s] cancelled", label)
    except ConnectionResetError:
        log.debug("[%s] connection reset", label)
    except OSError as exc:
        if getattr(exc, 'winerror', None) == 1236:
            log.debug("[%s] connection aborted by local system", label)
        else:
            log.error("[%s] unexpected OS error: %s", label, repr(exc))
    except Exception as exc:
        log.error("[%s] unexpected: %s", label, exc, exc_info=True)
    finally:
        stats.connections_active -= 1
        try:
            writer.close()
            await asyncio.wait_for(writer.wait_closed(), 5)
        except BaseException:
            writer.transport.abort()


_server_instance = None
_server_stop_event = None
_client_tasks: Set[asyncio.Task] = set()


async def _run(stop_event: Optional[asyncio.Event] = None, *, client_owner=None):
    global _server_instance, _server_stop_event, cf_h2_pool
    install_self_pipe_guard(asyncio.get_running_loop())
    _server_stop_event = stop_event

    reset_tcp_backoff()
    reset_cf_backoff()
    ws_pool.reset()
    cf_worker_pool.reset()
    _client_tasks.clear()
    cf_h2_pool = CfH2Pool() if proxy_config.h2_enabled else None

    user_cf_domains = proxy_config.cfproxy_user_domains
    stop_cfproxy_domain_refresh()
    if user_cf_domains:
        balancer.update_domains_list(user_cf_domains)

    secret_bytes = bytes.fromhex(proxy_config.secret)
    stopping = False
    connections_per_ip = {}
    owner_slots = asyncio.Semaphore(4)

    async def check_client_owner(peer, listener):
        async with owner_slots:
            return await asyncio.to_thread(client_owner, peer, listener)

    client_allowed = check_client_owner if client_owner is not None else None
    helper_routes = HelperRoutes() if proxy_config.helper_auto and proxy_config.helper_mode == "tls-pin" else None

    def client_cb(r, w):
        peer = w.get_extra_info('peername')
        # Use the actual TCP peer, never the untrusted PROXY protocol label.
        ip = str(peer[0]) if peer else '?'
        if (stopping or len(_client_tasks) >= MAX_CLIENT_CONNECTIONS
                or connections_per_ip.get(ip, 0) >= MAX_CLIENT_CONNECTIONS_PER_IP):
            w.close()
            return
        connections_per_ip[ip] = connections_per_ip.get(ip, 0) + 1
        task = asyncio.create_task(_handle_client(
            r, w, secret_bytes, client_allowed=client_allowed, helper_routes=helper_routes))
        _client_tasks.add(task)

        def release_client(done):
            try:
                # Cancellation before the coroutine's first step never enters
                # _handle_client's finally. Admission still owns its socket.
                if not w.is_closing():
                    w.close()
            finally:
                _client_tasks.discard(done)
                remaining = connections_per_ip[ip] - 1
                if remaining:
                    connections_per_ip[ip] = remaining
                else:
                    connections_per_ip.pop(ip, None)

        task.add_done_callback(release_client)

    server = await asyncio.start_server(client_cb, proxy_config.host, proxy_config.port)
    _server_instance = server
    if not user_cf_domains and proxy_config.fallback_cfproxy:
        start_cfproxy_domain_refresh()

    for sock in server.sockets:
        try:
            sock.setsockopt(_socket.IPPROTO_TCP, _socket.TCP_NODELAY, 1)
        except (OSError, AttributeError):
            pass

    link_host = get_link_host(proxy_config.host)
    ftls = proxy_config.fake_tls_domain
    dd_link = (f"tg://proxy?server={link_host}"
               f"&port={proxy_config.port}"
               f"&secret=dd{proxy_config.secret}")
    ee_link = ""
    if ftls:
        domain_hex = ftls.encode('ascii').hex()
        ee_link = (f"tg://proxy?server={link_host}"
                   f"&port={proxy_config.port}"
                   f"&secret=ee{proxy_config.secret}{domain_hex}")

    log.info("=" * 60)
    log.info("  Telegram MTProto WS Bridge Proxy")
    log.info("  Listening on   %s:%d", proxy_config.host, proxy_config.port)
    if client_allowed is not None:
        log.info("  Local client application restriction enabled")
    log.info("  Secret:        %s", proxy_config.secret,
             extra={"connection_info": True})
    if ftls:
        log.info("  Fake TLS:      %s", ftls)
    log.info("  Target DC IPs:")
    for dc in sorted(proxy_config.dc_redirects.keys()):
        ip = proxy_config.dc_redirects.get(dc)
        log.info("    DC%d: %s", dc, ip)
    if proxy_config.fallback_cfproxy:
        user_domain = ", ".join(proxy_config.cfproxy_user_domains) if proxy_config.cfproxy_user_domains else "auto"
        log.info("  CF proxy:      enabled (%s)", user_domain)
    if proxy_config.cfproxy_worker_domains:
        log.info("  CF worker:     enabled (%s)",
                 ", ".join(proxy_config.cfproxy_worker_domains))
    if cf_h2_pool is not None:
        log.info('  CF H2 media:   enabled')
    if proxy_config.disable_secure:
        log.info("  No secure:     enabled (port 80 for CF proxy/worker)")
    log.info("=" * 60)
    log.info("  Connect:")
    if ftls:
        log.info("    %s", ee_link, extra={"connection_info": True})
    else:
        log.info("    %s", dd_link, extra={"connection_info": True})
    log.info("=" * 60)

    async def log_stats():
        next_stats = time.monotonic() + 60
        next_tick = time.monotonic() + 5
        try:
            while True:
                await asyncio.sleep(5)
                now = time.monotonic()
                if log.isEnabledFor(logging.DEBUG):
                    if now - next_tick >= .25:
                        log.debug('NET LOOP late_ms=%.0f', (now - next_tick) * 1000)
                    log_ws_flow(now)
                    if cf_h2_pool is not None:
                        cf_h2_pool.log_flow(now)
                next_tick = time.monotonic() + 5
                if now < next_stats:
                    continue
                next_stats = now + 60
                log.info("stats: %s", stats.summary())
                if cf_h2_pool is not None:
                    cf_h2_pool.log_stats()
        except asyncio.CancelledError:
            raise

    log_stats_task = asyncio.create_task(log_stats())

    async def warmup():
        await ws_pool.warmup()
        await cf_worker_pool.warmup()

    await warmup()
    loop = asyncio.get_running_loop()
    refill_task = None

    def refresh_routes(online):
        nonlocal helper_routes, refill_task
        if stopping or (stop_event is not None and stop_event.is_set()):
            return
        if refill_task is not None and not refill_task.done():
            refill_task.cancel()
        # Existing relays own their sockets and route observations. Only
        # future clients should see the new selection and fresh idle pool.
        if helper_routes is not None:
            helper_routes = HelperRoutes()
        reset_tcp_backoff()
        ws_pool.reset()
        cf_worker_pool.reset(preserve_backoff=True)
        if online:
            refill_task = asyncio.create_task(warmup())

    def network_changed(online, replaced):
        loop.call_soon_threadsafe(refresh_routes, online)

    async def _quiet_cancel(t):
        if not t.done():
            t.cancel()
        try:
            await t
        except (asyncio.CancelledError, Exception):
            pass

    # start_server already accepts connections. Cancelling serve_forever()
    # would wait for all old clients before we could bind the new listener.
    stop_task = watchdog_task = None
    unregister = _watch_network(network_changed)
    try:
        if stop_event is not None:
            stop_task = asyncio.create_task(stop_event.wait())
        while True:
            async def _listener_watchdog():
                while True:
                    await asyncio.sleep(LISTENER_CHECK_INTERVAL)
                    socks = server.sockets
                    if not socks or all(s.fileno() < 0 for s in socks):
                        return

            watchdog_task = asyncio.create_task(_listener_watchdog())
            waiters = [watchdog_task]
            if stop_task is not None:
                waiters.append(stop_task)

            done, _ = await asyncio.wait(
                waiters, return_when=asyncio.FIRST_COMPLETED)

            if stop_task is not None and stop_task in done:
                break

            watchdog_task.result()
            log.warning(
                "Listening socket died, restarting server")
            server.close()
            for attempt in range(3):
                delay = LISTENER_RESTART_DELAY * (2 ** attempt)
                if stop_task is None:
                    await asyncio.sleep(delay)
                else:
                    await asyncio.wait([stop_task], timeout=delay)
                    if stop_event.is_set():
                        return
                try:
                    server = await asyncio.start_server(
                        client_cb, proxy_config.host, proxy_config.port)
                    break
                except OSError as exc:
                    if attempt == 2:
                        raise
                    log.warning("Listener rebind failed, retrying: %r", exc)
            _server_instance = server
            for sock in server.sockets:
                try:
                    sock.setsockopt(
                        _socket.IPPROTO_TCP, _socket.TCP_NODELAY, 1)
                except (OSError, AttributeError):
                    pass
            log.warning("Server restored, listening on %s:%d",
                        proxy_config.host, proxy_config.port)
    finally:
        stopping = True
        unregister()
        stop_cfproxy_domain_refresh()
        server.close()
        clients = list(_client_tasks)
        for task in clients:
            task.cancel()
        await asyncio.gather(*clients, return_exceptions=True)
        for task in (watchdog_task, stop_task, refill_task):
            if task is not None:
                await _quiet_cancel(task)
        await server.wait_closed()
        await ws_pool.close()
        await cf_worker_pool.close()
        if cf_h2_pool is not None:
            await cf_h2_pool.close()
            cf_h2_pool = None
        _server_instance = _server_stop_event = None
        log_stats_task.cancel()
        try:
            await log_stats_task
        except asyncio.CancelledError:
            pass
        try:
            server.close()
            await server.wait_closed()
        except Exception:
            pass
    _server_instance = None


def run_proxy(stop_event: Optional[asyncio.Event] = None):
    asyncio.run(_run(stop_event,))


def main(*, secret_override=None):
    ap = argparse.ArgumentParser(
        description='Telegram MTProto WebSocket Bridge Proxy')
    ap.add_argument('--port', type=int, default=1443,
                    help='Listen port (default 1443)')
    ap.add_argument('--host', type=str, default='127.0.0.1',
                    help='Listen host (default 127.0.0.1)')
    secret_input = ap.add_mutually_exclusive_group()
    secret_input.add_argument('--secret', type=str, default=None,
                    help='MTProto proxy secret (32 hex chars). '
                         'Deprecated: use --secret-file to avoid command-line exposure.')
    secret_input.add_argument('--secret-file', type=str, default=None, metavar='PATH',
                    help='Read the secret from a small private file (POSIX mode 0600/0400).')
    ap.add_argument('--show-connection-info', action='store_true',
                    help='Explicitly display the secret and connection links on the console. '
                         'Avoid this option when console output is collected as logs.')
    ap.add_argument('--dc-ip', metavar='DC:IP', nargs='?', action='append', const=None,
                    help='Target IP for a DC, e.g. --dc-ip 2:149.154.167.220')
    ap.add_argument('-v', '--verbose', action='store_true',
                    help='Debug logging')
    ap.add_argument('--log-file', type=str, default=None, metavar='PATH',
                    help='Log to file with rotation (default: stderr only)')
    ap.add_argument('--log-max-mb', type=float, default=5, metavar='MB',
                    help='Max log file size in MB before rotation (default 5)')
    ap.add_argument('--log-backups', type=int, default=1, metavar='N',
                    help='Number of rotated log files to keep (min 1; '
                         'rotation needs at least one backup to bound size)')
    ap.add_argument('--buf-kb', type=int, default=256, metavar='KB',
                    help='Socket send/recv buffer size in KB (default 256)')
    ap.add_argument('--pool-size', type=int, default=4, metavar='N',
                    help='WS connection pool size per DC (default 4, 0 disables direct WS)')
    ap.add_argument('--cfproxy-domain', action='append', default=None,
                    metavar='DOMAIN',
                    help='User defined Cloudflare-proxied domain for H2 media and WS fallback '
                         '(repeatable for multiple domains)')
    ap.add_argument('--cfproxy-worker-domain', action='append', default=None,
                    metavar='DOMAIN',
                    help='Cloudflare Worker domain for WS fallback '
                         '(tried before other fallback methods, '
                         'repeatable for multiple domains)')
    h2_flags = ap.add_mutually_exclusive_group()
    h2_flags.add_argument('--no-h2', action='store_true',
                         help='Disable HTTP/2 multiplexing for CF media (enabled by default)')
    h2_flags.add_argument('--cfproxy-h2-media', action='store_true', help=argparse.SUPPRESS)
    ap.add_argument('--no-cfproxy', action='store_true',
                    help='Disable Cloudflare proxy fallback')
    ap.add_argument('--no-secure', action='store_true',
                        help='Use 80 port for CF-proxy and CF-worker connections')
    ap.add_argument('--fake-tls-domain', type=str, default='',
                    metavar='DOMAIN',
                    help='Enable Fake TLS (ee-secret) masking with the given '
                         'SNI domain, e.g. example.com')
    ap.add_argument('--force-test-dc', action='store_true',
                    help='Force ALL traffic to Telegram TEST datacenters. '
                         'Not needed for Telegram Desktop (test DCs 10001+ '
                         'are detected automatically); use for clients that '
                         'signal test DCs as plain 1-3')
    ap.add_argument('--proxy-protocol', action='store_true',
                    help='Accept PROXY protocol v1 header '
                         '(for use behind nginx/haproxy with proxy_protocol on)')
    args = ap.parse_args()

    if args.dc_ip is None:
        args.dc_ip = [
            '2:149.154.167.220',
            '4:149.154.167.220',
        ]
    elif None in args.dc_ip:
        args.dc_ip = []

    try:
        dc_redirects = parse_dc_ip_list(args.dc_ip)
    except ValueError as e:
        log.error(str(e))
        sys.exit(1)

    from utils.cli_secrets import read_secret_file, redact_secret_arguments, validate_secret
    redact_secret_arguments(sys.argv)
    try:
        if secret_override is not None and (args.secret is not None or args.secret_file is not None):
            raise ValueError("Choose one secret input")
        secret_hex = (read_secret_file(args.secret_file) if args.secret_file is not None else
                      validate_secret(secret_override if secret_override is not None else args.secret)
                      if secret_override is not None or args.secret is not None else os.urandom(16).hex())
        resources = {"buf_kb": resource_value("buf_kb", args.buf_kb),
                     "pool_size": resource_value("pool_size", args.pool_size),
                     "log_max_mb": resource_value("log_max_mb", args.log_max_mb)}
    except (OSError, ValueError):
        ap.error("Invalid secret input or numeric resource settings; use a private --secret-file and values within the documented limits")

    proxy_config.port = args.port
    proxy_config.host = args.host
    proxy_config.secret = secret_hex
    proxy_config.dc_redirects = dc_redirects
    proxy_config.buffer_size = resources["buf_kb"] * 1024
    proxy_config.pool_size = resources["pool_size"]
    proxy_config.fallback_cfproxy = not args.no_cfproxy
    proxy_config.cfproxy_user_domains = coerce_domain_list(args.cfproxy_domain)
    proxy_config.cfproxy_worker_domains = coerce_domain_list(args.cfproxy_worker_domain)
    proxy_config.cfproxy_h2_media = not args.no_h2
    proxy_config.disable_secure = args.no_secure
    proxy_config.fake_tls_domain = args.fake_tls_domain.strip()
    proxy_config.proxy_protocol = args.proxy_protocol
    proxy_config.force_test_dc = args.force_test_dc

    log_level = logging.DEBUG if args.verbose else logging.INFO
    log_format = '%(asctime)s  %(levelname)-5s  %(message)s'
    root = logging.getLogger()
    root.setLevel(log_level)

    console = logging.StreamHandler()
    console.setFormatter(SensitiveDataFormatter(
        log_format, datefmt='%H:%M:%S',
        secrets=lambda: (proxy_config.secret, proxy_config.helper_token),
        allow_connection_info=args.show_connection_info,
    ))
    root.addHandler(console)
    if args.secret is not None or secret_override is not None:
        log.warning("Secret input through argv/environment is deprecated; use a private --secret-file")
    if not args.show_connection_info:
        log.info("Connection credentials are hidden; use --secret-file or explicitly --show-connection-info in a trusted terminal")

    if args.log_file:
        from utils.logging_setup import build_log_handler
        fh = build_log_handler(
            args.log_file,
            log_max_mb=resources["log_max_mb"],
            backups=args.log_backups,
        )
        fh.setFormatter(SensitiveDataFormatter(
            log_format, datefmt='%H:%M:%S',
            secrets=lambda: (proxy_config.secret, proxy_config.helper_token),
        ))
        root.addHandler(fh)

    logging.getLogger('asyncio').setLevel(logging.WARNING)
    logging.getLogger('httpx').setLevel(logging.WARNING)
    logging.getLogger('httpcore').setLevel(logging.WARNING)

    try:
        asyncio.run(_run())
    except KeyboardInterrupt:
        log.info("Shutting down. Final stats: %s", stats.summary())


if __name__ == '__main__':
    main()
