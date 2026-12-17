"""Desktop color selection, independent of CTk's system/light/dark mode."""

DESIGNS = ("emerald", "sapphire", "pearl", "amber")
_active = DESIGNS[0]


def normalize_design(value: object) -> str:
    return value if isinstance(value, str) and value in DESIGNS else DESIGNS[0]


def set_design(value: object) -> None:
    """Choose the default for new windows without changing existing previews."""
    global _active
    _active = normalize_design(value)


def current_design() -> str:
    return _active
