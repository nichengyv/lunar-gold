from .legacy_calc import legacy_calc


def summarize(items, tax_rate=0.0):
    subtotal = legacy_calc(items)
    return {"subtotal": subtotal, "total": round(subtotal * (1 + tax_rate), 2)}
