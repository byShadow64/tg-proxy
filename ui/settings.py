from __future__ import annotations

import socket
from copy import deepcopy
from dataclasses import dataclass
from typing import Union

from proxy import coerce_domain_list, parse_dc_ip_list
from ui.i18n import t
from utils.helper_config import helper_is_enabled
from proxy.config import RESOURCE_LIMITS, resource_value

UI_ONLY_KEYS = frozenset({
    "appearance", "design", "app_icon", "autostart", "check_updates", "auto_install_updates",
    "language", "log_max_mb",
})


@dataclass(frozen=True)
class SettingsChange:
    config: dict
    changed_keys: frozenset

    @property
    def requires_restart(self) -> bool:
        return bool(self.changed_keys - UI_ONLY_KEYS)


def prepare_settings(current: dict, values: dict, defaults: dict) -> SettingsChange:
    config = deepcopy(defaults)
    config.update(deepcopy(current))
    if "helper_enabled" in values and "helper_enabled" not in current:
        config["helper_enabled"] = helper_is_enabled(current)
    changed_keys = frozenset(
        key for key, value in values.items() if value != config.get(key)
    )
    config.update(deepcopy(values))
    return SettingsChange(config, changed_keys)


def validate_settings(values: dict, defaults: dict) -> Union[dict, str]:
    config = dict(values)

    host = values["host"].strip()
    try:
        socket.inet_aton(host)
    except OSError:
        return t("validation.bad_host")

    if "telegram_client_path" in values:
        client_path = values["telegram_client_path"]
        if not isinstance(client_path, str):
            return t("validation.telegram_client_path")
        client_path = client_path.strip()
        if client_path:
            from utils.windows_tcp_owner import validate_client_path, validate_loopback_host
            try:
                validate_loopback_host(host)
            except ValueError:
                return t("validation.telegram_client_host")
            try:
                client_path = validate_client_path(client_path)
            except ValueError:
                return t("validation.telegram_client_path")
        config["telegram_client_path"] = client_path
    
    try:
        port = int(values["port"].strip())
        if not 1 <= port <= 65535:
            raise ValueError
    except ValueError:
        return t("validation.bad_port")
    
    lines = [line.strip() for line in values["dc_ip"].splitlines() if line.strip()]
    try:
        parse_dc_ip_list(lines)
    except ValueError as exc:
        entry = getattr(exc, "entry", None)
        if entry is None:
            return str(exc)
        key = "dc_format" if getattr(exc, "kind", "invalid") == "format" else "dc_invalid"
        return t(f"validation.{key}", entry=entry)
    
    secret = values["secret"].strip()
    if len(secret) != 32:
        return t("validation.bad_secret_len")
    if any(char not in "0123456789abcdefABCDEF" for char in secret):
        return t("validation.bad_secret_hex")
    
    config.update(host=host, port=port, secret=secret, dc_ip=lines)

    for key in ("buf_kb", "pool_size", "log_max_mb"):
        try:
            config[key] = resource_value(key, values[key])
        except (ValueError, TypeError, KeyError):
            low, high = RESOURCE_LIMITS[key]
            return t("validation.resource_range", field=t("label." + key), minimum=low, maximum=high)

    for key in ("cfproxy_user_domain", "cfproxy_worker_domain"):
        if key in config:
            config[key] = coerce_domain_list(config[key])

    return config
