import unittest

from scheduler import parse_duration


class SchedulerTest(unittest.TestCase):
    def test_minutes_only(self):
        self.assertEqual(parse_duration("45m"), 45)

    def test_hours_only(self):
        self.assertEqual(parse_duration("2h"), 120)

    def test_hours_and_minutes(self):
        self.assertEqual(parse_duration("1h30m"), 90)

    def test_hours_and_minutes_with_space(self):
        self.assertEqual(parse_duration("2h 15m"), 135)

    def test_uppercase_and_whitespace(self):
        self.assertEqual(parse_duration("  1H 30M  "), 90)

    def test_invalid_raises(self):
        with self.assertRaises(ValueError):
            parse_duration("abc")

    def test_empty_raises(self):
        with self.assertRaises(ValueError):
            parse_duration("   ")


if __name__ == "__main__":
    unittest.main()
