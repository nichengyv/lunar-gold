import re

_DURATION_RE = re.compile(r"^(?:(\d+)\s*h)?\s*(?:(\d+)\s*m)?$")


def parse_duration(text):
    """Parse a duration like "45m", "2h" or "1h30m" into minutes."""
    if text is None:
        raise ValueError("duration must not be empty")
    value = text.strip().lower()
    if not value:
        raise ValueError("duration must not be empty")
    match = _DURATION_RE.fullmatch(value)
    if not match or (match.group(1) is None and match.group(2) is None):
        raise ValueError(f"invalid duration: {text!r}")
    hours = int(match.group(1)) if match.group(1) else 0
    minutes = int(match.group(2)) if match.group(2) else 0
    return hours * 60 + minutes
