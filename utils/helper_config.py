"""Resolve the helper switch without discarding its saved transport settings."""
from __future__ import annotations

import ipaddress


_HELPER_MODES = ("tls-pin", "legacy")


def backup_helper_ip(value: str, primary: str) -> str:
    """A backup always obtains its own signed lease, never the main server's token."""
    if not isinstance(value, str) or "%" in value:
        raise ValueError("Invalid backup address")
    if not value.strip():
        return ""
    address = ipaddress.ip_address(value.strip())
    if not address.is_global or address.is_multicast or getattr(address, "ipv4_mapped", None):
        raise ValueError("Invalid backup address")
    try:
        primary_ip = ipaddress.ip_address(primary.strip())
    except ValueError:
        primary_ip = None  # Manual TLS profiles may use a hostname.
    if address == primary_ip:
        raise ValueError("Duplicate helper")
    return str(address)


def helper_is_enabled(config: dict) -> bool:
    """Keep old active configurations working until the switch is persisted."""
    if "helper_enabled" in config:
        # JSON stores a boolean. Malformed strings such as "false" must never
        # turn an explicitly disabled helper into an active connection.
        return config["helper_enabled"] is True
    return config.get("helper_mode", "direct") in _HELPER_MODES


def effective_helper_mode(config: dict) -> str:
    """Choose the runtime route; enabling an old direct config defaults to TLS."""
    if not helper_is_enabled(config):
        return "direct"
    mode = config.get("helper_mode", "direct")
    return mode if mode in _HELPER_MODES else "tls-pin"
