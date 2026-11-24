"""Resolve the source process of a Windows loopback TCP connection."""

import ipaddress
import os
from pathlib import Path

import psutil


def validate_client_path(value: str) -> str:
    """Require an existing local executable deliberately selected by the user."""
    if not isinstance(value, str) or not value or len(value) >= 32768 or "\0" in value:
        raise ValueError("Invalid client executable path")
    path = Path(value.strip())
    try:
        if not path.is_absolute() or not path.drive.endswith(":"):
            raise ValueError("Invalid client executable path")
        path = path.resolve(strict=True)
        if not path.drive.endswith(":") or path.suffix.lower() != ".exe" or not path.is_file():
            raise ValueError("Invalid client executable path")
        return str(path)
    except (OSError, RuntimeError) as exc:
        raise ValueError("Invalid client executable path") from exc


def validate_loopback_host(host: str) -> None:
    if not isinstance(host, str) or not ipaddress.IPv4Address(host).is_loopback:
        raise ValueError("An application restriction requires IPv4 loopback")


def _validate_endpoint(endpoint) -> None:
    host, port = endpoint
    validate_loopback_host(host)
    if not isinstance(port, int) or not 1 <= port <= 65535:
        raise ValueError("Expected a TCP endpoint")


class WindowsTcpOwner:
    """Allow the selected executable path on IPv4 loopback only."""

    def __init__(self, client_path: str):
        self.client_path = os.path.normcase(validate_client_path(client_path))

    def allows(self, peer, listener) -> bool:
        try:
            _validate_endpoint(peer)
            _validate_endpoint(listener)
            # Reverse the accepted socket's endpoints to find the initiating
            # application rather than the proxy's own entry in the table.
            pid = next((entry.pid for entry in psutil.net_connections(kind="tcp4")
                        if entry.status == psutil.CONN_ESTABLISHED
                        and entry.laddr == peer and entry.raddr == listener), None)
            if not pid:
                return False
            process = psutil.Process(pid)
            image = os.path.normcase(validate_client_path(process.exe()))
            return image == self.client_path and process.is_running()
        except (psutil.Error, OSError, TypeError, ValueError):
            return False
