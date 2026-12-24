def legacy_calc(items):
    return sum(item["price"] * item["quantity"] for item in items)
