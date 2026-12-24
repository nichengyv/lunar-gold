import unittest

from inventory import summarize


class InventoryTest(unittest.TestCase):
    def setUp(self):
        self.items = [
            {"price": 30.0, "quantity": 2},
            {"price": 20.0, "quantity": 1},
        ]

    def test_subtotal(self):
        self.assertEqual(summarize(self.items)["subtotal"], 80.0)

    def test_summarize_with_tax(self):
        self.assertEqual(
            summarize(self.items, tax_rate=0.1),
            {"subtotal": 80.0, "total": 88.0},
        )

    def test_empty_items(self):
        self.assertEqual(summarize([]), {"subtotal": 0, "total": 0})


if __name__ == "__main__":
    unittest.main()
