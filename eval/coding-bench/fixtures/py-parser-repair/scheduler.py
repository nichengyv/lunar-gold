import re

_DURATION_RE = re.compile(r"(\d+)\s*([hm])")


def parse_duration(text):
    """Parse a duration like "45m", "2h" or "1h30m" into minutes."""
    if text is None:
        raise ValueError("duration must not be empty")
    value = text.strip().lower()
    if not value:
        raise ValueError("duration must not be empty")
    match = _DURATION_RE.search(value)
    if not match:
        raise ValueError(f"invalid duration: {text!r}")
    amount = int(match.group(1))
    unit = match.group(2)
    return amount * 60 if unit == "h" else amount
