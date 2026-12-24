from inventory.calculator import calculate_subtotal
from inventory.service import summarize


def main():
    items = [{"price": 30.0, "quantity": 2}, {"price": 20.0, "quantity": 1}]
    print("subtotal:", calculate_subtotal(items))
    print("summary:", summarize(items, tax_rate=0.1))


if __name__ == "__main__":
    main()
