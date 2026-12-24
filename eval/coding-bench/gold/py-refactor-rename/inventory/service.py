from .calculator import calculate_subtotal


def summarize(items, tax_rate=0.0):
    subtotal = calculate_subtotal(items)
    return {"subtotal": subtotal, "total": round(subtotal * (1 + tax_rate), 2)}
