import unittest

from config_loader import merge_config


class MergeConfigTest(unittest.TestCase):
    def test_merges_nested_dicts_without_mutating_inputs(self):
        base = {"db": {"host": "localhost", "port": 5432}, "debug": False}
        override = {"db": {"port": 3306}}

        merged = merge_config(base, override)

        self.assertEqual(
            merged,
            {"db": {"host": "localhost", "port": 3306}, "debug": False},
        )
        self.assertEqual(base, {"db": {"host": "localhost", "port": 5432}, "debug": False})
        self.assertEqual(override, {"db": {"port": 3306}})

    def test_override_replaces_scalars_and_lists(self):
        base = {"hosts": ["a", "b"], "name": "svc"}
        override = {"hosts": ["c"], "name": "api"}

        self.assertEqual(merge_config(base, override), {"hosts": ["c"], "name": "api"})

    def test_adds_new_nested_keys(self):
        self.assertEqual(
            merge_config({"a": {"x": 1}}, {"a": {"y": 2}}),
            {"a": {"x": 1, "y": 2}},
        )

    def test_rejects_non_dict_inputs(self):
        with self.assertRaises(TypeError):
            merge_config([], {})
        with self.assertRaises(TypeError):
            merge_config({}, None)


if __name__ == "__main__":
    unittest.main()
