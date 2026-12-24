from cart import calculate_subtotal


def calculate_total(items, tax_rate=0.0, discount_code=None):
    subtotal = calculate_subtotal(items)
    code = (discount_code or "").strip().upper()
    if code == "SAVE10":
        subtotal = subtotal - 10.0
    elif code == "SAVE20":
        subtotal = subtotal * 0.8
    elif code != "":
        raise ValueError(f"unknown discount code: {discount_code}")
    tax = subtotal * tax_rate
    return round(subtotal + tax, 2)
