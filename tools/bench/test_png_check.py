"""Tests for png_check.py's reading of results and its criteria: `py -m unittest discover tools/bench` from the repository root."""
import json
import unittest

import png_check as pc


def page(n: int, ratio: float = 0.7, w: int = 1400, h: int = 2000, **changes) -> list[dict]:
    named = {"kind": "RGB 8", "w": w, "h": h}
    times = {"wallMs": {"median": 10.0}, "cpuMs": {"median": 9.0}}
    return [
        {"check": f"0/{n}", **named, "taken": changes.get("taken", True), "refused": None, "equal": changes.get("equal", True)},
        {"time": f"0/{n}", **named, "platform": times, "libdeflate": times, "ratio": ratio, "valid": changes.get("valid", True)},
        {"memory": f"0/{n}", **named, "platform": {"peakMb": 11.0}, "libdeflate": {"peakMb": 12.0}},
        {"cancel": f"0/{n}", **named, "canceled": True, "afterMs": 4.0},
    ]


def failed(*pages: list[dict], more: tuple = ()) -> list[str]:
    text = "\n".join(json.dumps(line) for lines in pages for line in lines) + "\n" + "\n".join(json.dumps(o) for o in more)
    return [v["criterion"] for v in pc.judge(pc.parse(text)) if not v["pass"]]


class Criteria(unittest.TestCase):
    def test_a_good_run_passes(self):
        self.assertEqual([], failed(page(0), page(1, 0.85), page(2, 0.9)))

    def test_the_bound_is_the_median_of_typical_pages_taken(self):
        self.assertEqual(1, len(failed(page(0, 0.86))))
        self.assertEqual([], failed(page(0, 0.86), page(1, 0.8), page(2, 0.7)))
        # Neither a small nor a large page counts, nor one the candidate left to Android.
        self.assertEqual(1, len(failed(page(0, 0.86), page(1, 0.5, 500, 750), page(2, 0.5, 4000, 6000), page(3, 0.5, taken=False), page(4, 0.5, taken=False))))
        self.assertEqual([], failed(page(0, 0.8, 1000, 1500), page(1, 0.8, 2000, 3000)))

    def test_one_slow_page_of_any_size_fails(self):
        self.assertEqual([], failed(page(0), page(1, 1.05, 500, 750)))
        self.assertEqual(1, len(failed(page(0), page(1, 1.06, 500, 750))))
        self.assertEqual(1, len(failed(page(0), page(1, 1.06, taken=False))))

    def test_unequal_pages_invalid_timings_and_failures(self):
        self.assertEqual(1, len(failed(page(0), page(1, equal=False))))
        self.assertEqual(1, len(failed(page(0), page(1, valid=False))))
        self.assertEqual(1, len(failed(page(0), more=({"failed": "IOException: x"},))))
        self.assertEqual([], failed(page(0), more=({"memory": "0/1", "failed": "peak not reset"},)))

    def test_nothing_measured_passes_nothing(self):
        self.assertEqual(5, len(failed()))


if __name__ == "__main__":
    unittest.main()
