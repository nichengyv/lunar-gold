import unittest

from pricing import calculate_total


class PricingTest(unittest.TestCase):
    def setUp(self):
        self.items = [
            {"price": 100.0, "quantity": 2},
            {"price": 50.0, "quantity": 1},
        ]

    def test_no_discount(self):
        self.assertEqual(calculate_total(self.items), 250.0)

    def test_save10_is_ten_percent_discount(self):
        self.assertEqual(calculate_total(self.items, discount_code="SAVE10"), 225.0)

    def test_save10_with_tax(self):
        self.assertEqual(calculate_total(self.items, tax_rate=0.1, discount_code="save10"), 247.5)

    def test_save20_still_works(self):
        self.assertEqual(calculate_total(self.items, discount_code="SAVE20"), 200.0)

    def test_unknown_code_raises(self):
        with self.assertRaises(ValueError):
            calculate_total(self.items, discount_code="SAVE99")

    def test_blank_code_means_no_discount(self):
        self.assertEqual(calculate_total(self.items, discount_code="  "), 250.0)


if __name__ == "__main__":
    unittest.main()
