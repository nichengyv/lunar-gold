from inventory.legacy_calc import legacy_calc
from inventory.service import summarize


def main():
    items = [{"price": 30.0, "quantity": 2}, {"price": 20.0, "quantity": 1}]
    print("subtotal:", legacy_calc(items))
    print("summary:", summarize(items, tax_rate=0.1))


if __name__ == "__main__":
    main()
