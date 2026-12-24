"""Tests for png_check.py's reading of results and its criteria: `py -m unittest discover tools/bench` from the repository root."""
import json
import struct
import unittest
import zlib

import png_check as pc


def page(n: int, ratio: float = 0.7, w: int = 1400, h: int = 2000, **changes) -> list[dict]:
    named = {"kind": changes.get("kind", "RGB 8"), "w": w, "h": h}
    times = {"wallMs": {"median": 10.0}, "cpuMs": {"median": 9.0}}
    return [
        {"check": f"0/{n}", **named, "taken": changes.get("taken", True), "refused": changes.get("refused"), "equal": changes.get("equal", True)},
        {"time": f"0/{n}", **named, "platform": times, "libdeflate": times, "ratio": ratio, "shownRatio": changes.get("shown", ratio), "valid": changes.get("valid", True)},
        {"memory": f"0/{n}", **named, "platform": {"peakMb": 11.0}, "libdeflate": {"peakMb": 12.0}, "shown": {"peakMb": 23.0}},
        {"cancel": f"0/{n}", **named, "canceled": True, "afterMs": 4.0},
    ]


def failed(*pages: list[dict], more: tuple = (), sent: int = 0, count: int | None = None) -> list[str]:
    lines = [{"sent": sent}, {"source": 0, "pages": len(pages) if count is None else count}, *(line for lines in pages for line in lines), *more]
    text = "\n".join(map(json.dumps, lines))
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
        # Nor one of another depth.
        self.assertEqual(1, len(failed(page(0, 0.86), page(1, 0.5, kind="gray 1"), page(2, 0.5, kind="palette 4 interlaced"))))
        self.assertEqual([], failed(page(0, 0.86), page(1, 0.5, kind="gray+alpha 8"), page(2, 0.5, kind="gray 8 interlaced")))

    def test_one_slow_page_of_any_size_fails(self):
        self.assertEqual([], failed(page(0), page(1, 1.05, 500, 750)))
        # Slow alone, it is slow with the copy too.
        self.assertEqual(2, len(failed(page(0), page(1, 1.06, 500, 750))))
        self.assertEqual(2, len(failed(page(0), page(1, 1.06, taken=False))))
        self.assertEqual(1, len(failed(page(0), page(1, 0.9, shown=1.06))))

    def test_pages_left_out_fail(self):
        self.assertEqual(1, len(failed(page(0), page(1), count=3)))
        self.assertEqual(1, len(failed(page(0), page(1), sent=3)))
        self.assertEqual([], failed(page(0), page(1), sent=2))
        self.assertEqual(1, len(failed(page(0), page(1)[:1])))
        # One that is no PNG is told of.
        self.assertEqual([], failed(page(0), page(1), count=3, more=({"other": "0/2"},)))
        self.assertEqual(1, len(failed(page(0), more=({"source": 1, "pages": 0},))))

    def test_a_synthetic_page_left_to_android_fails(self):
        self.assertEqual(1, len(failed(page(0), page(1, taken=False, refused="damaged"), sent=2)))
        self.assertEqual([], failed(page(0), page(1, taken=False, refused="16-bit color"), sent=2))
        # The user's own may be anything.
        self.assertEqual([], failed(page(0), page(1, taken=False, refused="damaged")))

    def test_unequal_pages_invalid_timings_and_failures(self):
        self.assertEqual(1, len(failed(page(0), page(1, equal=False))))
        self.assertEqual(1, len(failed(page(0), page(1, valid=False))))
        self.assertEqual(1, len(failed(page(0), more=({"failed": "IOException: x"},))))
        self.assertEqual([], failed(page(0), more=({"memory": "0/1", "failed": "peak not reset"},)))

    def test_nothing_measured_passes_nothing(self):
        verdicts = pc.judge(pc.parse(""))
        self.assertEqual(["it ran to its end without a failure", "the candidate took each synthetic page it is to take"], [v["criterion"] for v in verdicts if v["pass"]])


def unfiltered(raw: bytes, length: int, step: int) -> list[bytes]:
    rows, above = [], bytes(length)
    for at in range(0, len(raw), length + 1):
        row = bytearray(raw[at + 1:at + 1 + length])
        for i in range(length):
            a, b, c = row[i - step] if i >= step else 0, above[i], above[i - step] if i >= step else 0
            p = a + b - c
            nearest = min((a, b, c), key=lambda v: abs(p - v))
            row[i] = (row[i] + (0, a, b, (a + b) // 2, nearest)[raw[at]]) & 255
        rows.append(bytes(row))
        above = row
    return rows


class Pages(unittest.TestCase):
    def test_rows_are_packed_from_the_high_bits(self):
        self.assertEqual(b"\xa0\x80", pc.packed([1, 0, 1, 0, 0, 0, 0, 0, 1], 1))
        self.assertEqual(b"\x1b\xc0", pc.packed([0, 1, 2, 3, 3], 2))
        self.assertEqual(b"\x1f", pc.packed([1, 15], 4))
        self.assertEqual(b"\x01\x02", pc.packed([258], 16))

    def test_every_filter_is_undone(self):
        rows = [[(x * x + 31 * y * x + y) % 251 for x in range(3 * 7)] for y in range(11)]
        data = pc.png(7, 11, pc.RGB, 8, rows)
        at = data.index(b"IDAT")
        raw = zlib.decompress(data[at + 4:at + 4 + struct.unpack(">I", data[at - 4:at])[0]])
        self.assertEqual({0, 1, 2, 3, 4}, set(raw[::22]))
        self.assertEqual([bytes(r) for r in rows], unfiltered(raw, 21, 3))

    def test_every_kind_makes_a_page(self):
        rgb = bytes((x * 40 + y * 20 + c * 9) % 256 for y in range(6) for x in range(5) for c in range(3))
        for name, *kind in pc.KINDS:
            data = pc.kind_page(rgb, 5, 6, *kind)
            self.assertEqual((5, 6, kind[1], kind[0], int(kind[3])), struct.unpack(">IIBBxxB", data[16:29]), name)
            self.assertEqual(kind[2], b"tRNS" in data, name)


if __name__ == "__main__":
    unittest.main()
