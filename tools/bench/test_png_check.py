"""Tests for png_check.py's reading of results and its criteria: `py -m unittest discover tools/bench` from the repository root."""
import contextlib
import io
import json
import struct
import tempfile
import types
import unittest
import zlib
from pathlib import Path

import png_check as pc


def page(n: int, ratio: float = 0.7, w: int = 1400, h: int = 2000, source: int = 0, **changes) -> list[dict]:
    named = {"kind": changes.get("kind", "RGB 8"), "w": w, "h": h}
    of = {"gray": changes.get("gray", False), "profiled": changes.get("profiled", False)}
    times = {"wallMs": {"median": changes.get("android", 10.0)}, "cpuMs": {"median": 9.0}}
    return [
        {"check": f"{source}/{n}", **named, **of, "taken": changes.get("taken", True), "refused": changes.get("refused"), "equal": changes.get("equal", True)},
        {"time": f"{source}/{n}", **named, "platform": times, "libdeflate": times, "ratio": ratio, "shownRatio": changes.get("shown", ratio), "valid": changes.get("valid", True),
         **({"triedMs": changes["tried"]} if "tried" in changes else {})},
        {"memory": f"{source}/{n}", **named, "platform": {"peakMb": 11.0}, "libdeflate": {"peakMb": 12.0}, "shown": {"peakMb": 23.0}},
        {"cancel": f"{source}/{n}", **named, "canceled": True, "afterMs": 4.0},
    ]


def gray(n: int, ratio: float = 0.7, **changes) -> list[dict]:
    return page(n, ratio, **{"kind": "gray 8", "gray": True, **changes})


def result(*pages: list[dict], sent: int = 0) -> str:
    """The lines of a run over [pages], of which the first [sent] are synthetic."""
    counts = {}
    for lines in pages:
        source = int(lines[0]["check"].split("/")[0])
        counts[source] = counts.get(source, 0) + 1
    lines = [{"sent": sent}, *({"source": s, "pages": n} for s, n in counts.items()), *(line for lines in pages for line in lines)]
    return "\n".join(map(json.dumps, lines))


def failed(*pages: list[dict], more: tuple = (), sent: int = 0, count: int | None = None) -> list[str]:
    lines = [{"sent": sent}, {"source": 0, "pages": len(pages) if count is None else count}, *(line for lines in pages for line in lines), *more]
    text = "\n".join(map(json.dumps, lines))
    return [v["criterion"] for v in pc.judge(pc.parse(text))[3:] if not v["pass"]]


class GrayPages(unittest.TestCase):
    def passes(self, *pages: list[dict], sent: int = 0) -> list[bool]:
        """Whether the median and the slower gray pages pass."""
        verdicts = pc.judge(pc.parse(result(*pages, sent=sent)))[:2]
        self.assertTrue(all("gray" in v["criterion"] for v in verdicts))
        return [v["pass"] for v in verdicts]

    def test_the_median_is_at_most_85_percent(self):
        self.assertEqual([True, True], self.passes(gray(0, 0.85)))
        self.assertEqual([False, True], self.passes(gray(0, 0.86)))
        self.assertEqual([True, True], self.passes(gray(0, 0.99), gray(1, 0.8), gray(2, 0.5)))

    def test_no_gray_page_but_one_is_slower(self):
        fast = [gray(n, 0.5) for n in range(2, 5)]
        self.assertEqual([True, True], self.passes(gray(0, 1.3), gray(1, 1.0), *fast))
        self.assertEqual([True, False], self.passes(gray(0, 1.3), gray(1, 1.1), *fast))
        # Under 1 ms is no slower page, however large a share it is.
        self.assertEqual([True, True], self.passes(gray(0, 1.3), gray(1, 1.09), *fast))
        self.assertEqual([True, True], self.passes(gray(0, 1.3), gray(1, 1.4, android=2.0), *fast))
        self.assertEqual([True, False], self.passes(gray(0, 1.3), gray(1, 1.01, android=100.0), *fast))

    def test_no_gray_page_but_one_is_slower_shown_at_its_own_size(self):
        def shown(*pages: list[dict]) -> bool:
            verdict = pc.judge(pc.parse(result(*pages)))[2]
            self.assertIn("gray page takes over 100% shown", verdict["criterion"])
            return verdict["pass"]

        self.assertTrue(shown(gray(0, 0.8, shown=1.1), gray(1, 0.8), page(2, 0.8, shown=1.1)))
        self.assertFalse(shown(gray(0, 0.8, shown=1.1), gray(1, 0.8, shown=1.1)))
        # Android's bitmap needs no copy: a page left to it is slower by the time to refuse it alone.
        self.assertTrue(shown(*(gray(n, 1.0, shown=1.2, taken=False, refused="profile", tried=0.02) for n in range(2))))
        self.assertFalse(shown(*(gray(n, 1.0, taken=False, refused="profile", tried=1.0) for n in range(2))))

    def test_the_recorded_run_passes_without_the_kinds_left(self):
        # The gray pages that took over 100 % shown at their own size in the first run on the reference tablet: Android's ms, and the share.
        slow = [("gray 1", 6.93, 1.042), ("gray 8", 4.22, 1.131), ("gray 8", 4.46, 1.041), ("gray 8", 4.08, 1.156), ("gray+alpha 8", 7.39, 1.09), ("gray 8", 9.26, 1.014),
                ("gray 8", 9.56, 1.005), ("gray 8", 9.14, 1.001), ("gray+alpha 8", 13.94, 1.139), ("gray+alpha 8", 14.69, 1.091), ("gray+alpha 8", 13.5, 1.173), ("gray 1", 14.97, 1.031),
                ("gray 8", 18.28, 1.052), ("gray 8", 19.28, 1.013), ("gray 8", 17.23, 1.118), ("gray 8", 21.3, 1.003), ("gray+alpha 8", 32.47, 1.069), ("gray 8", 14.6, 1.049), ("gray 8", 14.68, 1.055)]

        def verdicts(left: bool) -> list[dict]:
            pages = [gray(n, 0.6, kind=kind, shown=shown, android=ms, **({"taken": False, "refused": "kind", "tried": 0.0} if left and kind == "gray+alpha 8" else {}))
                     for n, (kind, ms, shown) in enumerate(slow)]
            return [v for v in pc.judge(pc.parse(result(*pages))) if "shown at its own size" in v["criterion"]]

        self.assertEqual([(True, [["0/14", "gray 8", 1.118, 2.03]])] * 2, [(v["pass"], v["found"]) for v in verdicts(left=True)])
        self.assertEqual([(False, 5), (False, 5)], [(v["pass"], len(v["found"])) for v in verdicts(left=False)])

    def test_color_pages_do_not_make_up_for_them(self):
        self.assertEqual([False, False], self.passes(gray(0, 1.1), gray(20, 1.1), *(page(n, 0.3) for n in range(1, 20))))
        self.assertEqual([True, True], self.passes(gray(0, 0.8), *(page(n, 1.04) for n in range(1, 20))))
        # Nor they for color ones, of which there must be some.
        self.assertEqual([], failed(page(0, 0.85), *(gray(n, 0.7) for n in range(1, 20))))
        slow = ["typical color pages take at most 85% of the time at the median"]
        self.assertEqual(slow, failed(page(0, 1.04), *(gray(n, 0.7) for n in range(1, 20))))
        self.assertEqual(slow, failed(gray(0, 0.7)))
        # However they are stored: what counts is their pixels.
        for kind in ("gray 1", "gray 2", "gray 4", "gray+alpha 8", "RGB 8", "palette 4"):
            self.assertEqual([False, False], self.passes(gray(0, 1.1, kind=kind), gray(2, 1.1, kind=kind), page(1, 0.3)), kind)
        self.assertEqual([False, False], self.passes(page(0), page(1)))
        self.assertEqual([False, False], self.passes(gray(0, 0.5, kind="gray 16")))

    def test_synthetic_pages_do_not_make_up_for_ones_own(self):
        made = [gray(n, 0.5) for n in range(20)]
        self.assertEqual([False, True], self.passes(*made, gray(0, 0.9, source=1), sent=20))
        self.assertEqual([True, True], self.passes(*made, gray(0, 0.85, source=1), sent=20))
        self.assertEqual([False, True], self.passes(*(gray(n, 0.9) for n in range(3)), *(gray(n, 0.5, source=1) for n in range(9)), sent=3))

    def test_other_gray_pages_do_not_make_up_for_8_bit_gray(self):
        others = [gray(n, 0.5, kind=kind) for n, kind in enumerate(("gray 1", "gray 4", "gray+alpha 8", "RGB 8", "palette 8"), 10)]
        self.assertEqual([False, True], self.passes(gray(0, 0.86), *others))
        self.assertEqual([False, True], self.passes(gray(0, 0.86, kind="gray 8 interlaced"), *others))
        self.assertEqual([True, True], self.passes(gray(0, 0.85), *others))
        # Nor it for them.
        self.assertEqual([False, True], self.passes(gray(0, 0.5), gray(1, 0.9, kind="RGB 8"), gray(2, 0.9, kind="RGB 8")))
        self.assertEqual([True, True], self.passes(*others))

    def test_pages_left_to_android_gain_nothing(self):
        left = [gray(n, 1.0, taken=False, refused="chunk iCCP", tried=0.01) for n in range(3)]
        self.assertEqual([False, True], self.passes(*left, gray(3, 0.5), gray(4, 0.5)))

    def test_pages_left_to_android_are_slower_by_the_time_to_refuse_them(self):
        def left(ratio: float, tried: float, refused: str = "profile") -> list[bool]:
            return self.passes(*(gray(n, ratio, taken=False, refused=refused, tried=tried) for n in range(2)), *(gray(n, 0.5) for n in range(2, 5)))

        for refused in ("profile", "color space", "chunk iCCP", "damaged"):
            self.assertEqual([True, False], left(1.0, 1.0, refused))
            self.assertEqual([True, False], left(0.9, 1.0, refused))
            self.assertEqual([True, True], left(1.0, 0.9, refused))
            # The spread of the two decodes does not count.
            self.assertEqual([True, True], left(1.2, 0.02, refused))
        # Without that time, the decodes tell.
        self.assertEqual([True, False], self.passes(*(gray(n, 1.2, taken=False, refused="profile") for n in range(2)), *(gray(n, 0.5) for n in range(2, 5))))

    def test_adopted_only_when_all_criteria_hold(self):
        def adopted(*pages: list[dict]) -> tuple[bool, str]:
            with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(io.StringIO()) as told:
                Path(tmp, "results.jsonl").write_text(result(*pages), encoding="utf-8")
                try:
                    pc.report(types.SimpleNamespace(out=tmp))
                    return True, told.getvalue()
                except SystemExit as e:
                    self.assertEqual(1, e.code)
                    return False, told.getvalue()

        ok, told = adopted(gray(0), page(1))
        self.assertTrue(ok)
        self.assertTrue(told.startswith("gray pages: pass\n"))
        self.assertIn("the candidate: adopt it\n", told)
        ok, told = adopted(gray(0, 0.9), page(1, 0.3), page(2, 0.3))
        self.assertFalse(ok)
        self.assertTrue(told.startswith("gray pages: FAIL\n"))
        self.assertIn("the candidate: do not adopt it\n", told)
        # Good gray pages alone do not do either.
        ok, told = adopted(gray(0), page(1, 1.06))
        self.assertFalse(ok)
        self.assertTrue(told.startswith("gray pages: pass\n"))
        self.assertIn("the candidate: do not adopt it\n", told)


class Profiles(unittest.TestCase):
    def test_ones_own_pages_left_for_a_profile_are_counted(self):
        own = [
            page(0, source=1, profiled=True, taken=False, refused="profile"),
            gray(1, source=1, profiled=True, taken=False, refused="chunk iCCP"),
            gray(2, source=2, profiled=True),
            page(3, source=1, profiled=True, taken=False, refused="16-bit color"),
            page(4, source=1, taken=False, refused="color space"),
        ]
        made = gray(0, profiled=True, taken=False, refused="chunk iCCP")
        self.assertEqual("your pages: 5, with a color profile 4, left to Android for it 2 (1 gray)", pc.profiles(pc.parse(result(made, *own, sent=1))))
        self.assertIsNone(pc.profiles(pc.parse(result(made, sent=1))))

    def test_a_profile_goes_after_the_header(self):
        data = pc.png(2, 2, pc.GRAY, 8, [[0, 1], [2, 3]])
        profile = pc.icc(b"GRAY", pc.dot_gain())
        got = pc.with_profile(data, profile)
        size = struct.unpack(">I", got[33:37])[0]
        chunk = got[37:41 + size]
        self.assertEqual(b"iCCP", chunk[:4])
        self.assertEqual(profile, zlib.decompress(chunk[chunk.index(b"\0") + 2:]))
        self.assertEqual(zlib.crc32(chunk), struct.unpack(">I", got[41 + size:45 + size])[0])
        self.assertEqual(data, got[:33] + got[45 + size:])

    def test_profiles_are_whole(self):
        for name, stored, profile in pc.PROFILED:
            data = profile()
            size, count = struct.unpack(">I", data[:4])[0], struct.unpack(">I", data[128:132])[0]
            self.assertEqual((len(data), b"mntr", b"RGB " if stored == "rgb" else b"GRAY", b"XYZ ", b"acsp"), (size, data[12:16], data[16:20], data[20:24], data[36:40]), name)
            tags = [struct.unpack(">4s2I", data[132 + 12 * i:144 + 12 * i]) for i in range(count)]
            self.assertEqual(7 if stored == "rgb" else 2, count)
            for tag, at, length in tags:
                self.assertEqual(0, at % 4)
                self.assertIn(data[at:at + 4], (b"XYZ ", b"curv"))
                self.assertLessEqual(at + length, len(data))


class MangaPages(unittest.TestCase):
    def test_a_tone_is_as_dark_as_asked(self):
        for pitch in (6, 8, 11):
            for dark in (0.1, 0.3, 0.5):
                rows = pc.tone(pitch, dark)
                self.assertEqual((pitch, {pitch}), (len(rows), {len(r) for r in rows}))
                self.assertAlmostEqual(dark, 1 - sum(map(sum, rows)) / 255 / pitch ** 2, delta=0.06)

    def test_a_page_has_tones_and_ink(self):
        rows, art = pc.manga_art(280, 200, 3)
        self.assertEqual((200, {280}), (len(rows), {len(r) for r in rows}))
        self.assertGreater(len({v for r in rows for v in r}), 4)
        self.assertTrue(all(kind in art for kind in ("line ", "path ", "ellipse ", "rectangle ")))
        self.assertEqual((rows, art), pc.manga_art(280, 200, 3))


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

    def test_two_slow_pages_of_any_size_fail(self):
        def two(ratio: float, *size: int, **changes) -> int:
            return len(failed(*(page(n) for n in range(3)), *(page(n, ratio, *size, **changes) for n in (3, 4))))

        self.assertEqual([], failed(page(0), page(1, 1.3, 500, 750)))
        # Slow alone, they are slow with the copy too.
        self.assertEqual(2, two(1.1, 500, 750))
        self.assertEqual(2, two(1.1, taken=False))
        self.assertEqual(1, two(0.8, shown=1.1))
        # Neither under 1 ms nor up to 105%.
        self.assertEqual(0, two(1.09, 500, 750))
        self.assertEqual(0, two(1.05, 500, 750, android=100.0))
        self.assertEqual(2, two(1.06, 500, 750, android=100.0))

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

    def test_the_kinds_the_app_leaves_are_left(self):
        for kind in ("gray+alpha 8", "gray+alpha 16", "palette 8", "RGB 16", "palette 8 interlaced"):
            self.assertEqual([], failed(page(0), page(1, 1.0, kind=kind, taken=False, refused="kind", tried=0.0), sent=2), kind)
        for kind in ("gray 8", "gray 16", "palette 4", "RGB 8", "RGBA 8"):
            self.assertEqual(["the candidate took each synthetic page it is to take"], failed(page(0), page(1, kind=kind, taken=False, refused="kind", tried=0.0), sent=2), kind)

    def test_two_decodes_by_android_are_no_slower_page(self):
        self.assertEqual([], failed(page(0), *(page(n, 1.2, taken=False, refused="kind", tried=0.0) for n in (1, 2))))
        # What it took to refuse one counts.
        self.assertEqual(2, len(failed(page(0), *(page(n, 1.0, taken=False, refused="profile", tried=1.0) for n in (1, 2)))))

    def test_unequal_pages_invalid_timings_and_failures(self):
        self.assertEqual(1, len(failed(page(0), page(1, equal=False))))
        self.assertEqual(1, len(failed(page(0), page(1, valid=False))))
        self.assertEqual(1, len(failed(page(0), more=({"failed": "IOException: x"},))))
        self.assertEqual([], failed(page(0), more=({"memory": "0/1", "failed": "peak not reset"},)))

    def test_a_synthetic_page_left_for_its_profile_fails(self):
        self.assertEqual(1, len(failed(page(0), page(1, taken=False, refused="profile"), sent=2)))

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
