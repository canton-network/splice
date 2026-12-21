# Copyright © Splice contributors

# TODO(#8088): add real unit tests for scripts/performance; this is only a smoke test

import unittest

import check_perf_thresholds


class ExtractThresholdTest(unittest.TestCase):
    def test_max(self) -> None:
        self.assertEqual(check_perf_thresholds.extract_threshold({"max": 5}), 5.0)

    def test_unusable(self) -> None:
        self.assertIsNone(check_perf_thresholds.extract_threshold({}))
        self.assertIsNone(check_perf_thresholds.extract_threshold({"max": "x"}))
        self.assertIsNone(check_perf_thresholds.extract_threshold(3))


if __name__ == "__main__":
    unittest.main()
