def merge_config(base, override):
    if not isinstance(base, dict) or not isinstance(override, dict):
        raise TypeError("base and override must be dicts")
    merged = dict(base)
    for key, value in override.items():
        if isinstance(value, dict) and isinstance(merged.get(key), dict):
            merged[key] = merge_config(merged[key], value)
        else:
            merged[key] = value
    return merged
