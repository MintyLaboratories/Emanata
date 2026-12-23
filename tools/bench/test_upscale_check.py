"""Tests for upscale_check.py's reading of logs and its criteria: `py -m unittest discover tools/bench` from the repository root."""
import json
import unittest

import upscale_check as uc

T = "12-23 10:00:00.000  1000  1001 I "


def made(n: int) -> str:
    return "\n".join([T + "UpscaleWork: page made: 2000x3000, models 4100 ms, encoder 2400 ms, 800000 to 1500000 bytes"] * n)


def told(what: str, **values) -> str:
    return T + f"CompactCheck: upscale {what} {json.dumps(values)}"


PLAN = told("plan", models="m", pages=10, kept=1, seconds=60.0, bytes=9)
CHECK = dict(file=True, bytes=1, pages=10, expected=10, wrong="", mark=True, aiOff=True, sizes=10, seams=7, joined=1)
END = told("end", outcome="Done", error=None, seconds=80, paused=15)
DONE = T + "CompactCheck: done"


def log(n: int = 9, peak: int = 700, end: str = END, **check) -> str:
    return "\n".join([PLAN, made(n), told("memory", page=1, nativePeakMb=peak), end, told("check", **{**CHECK, **check}), DONE])


def failed(check: str, text: str, **facts) -> list[str]:
    return [v["criterion"] for v in uc.judge(check, text, {"same": True, **facts}) if not v["pass"]]


class Reading(unittest.TestCase):
    def test_pages_and_reports(self):
        f = uc.parse(log(n=2) + "\nsomething else")
        self.assertEqual({"mp": 6.0, "models": 4100, "encoder": 2400, "before": 800000, "after": 1500000}, f["made"][0])
        self.assertEqual([2, 1, 1, 1, 1], [len(f[k]) for k in ("made", "plan", "memory", "end", "check")])
        self.assertTrue(uc.ends(1)(log()))
        self.assertFalse(uc.ends(2)(log()))

    def test_nothing_planned_is_a_failure(self):
        self.assertEqual(["the run was planned"], failed("beside", DONE))


class Criteria(unittest.TestCase):
    def test_a_good_run_passes_each(self):
        self.assertEqual([], failed("beside", log()))
        self.assertEqual([], failed("again", log()))
        self.assertEqual([], failed("resume", told("end", outcome="Canceled", seconds=30, paused=0) + "\n" + log()))
        self.assertEqual([], failed("killed", log(n=10), back=4.0))
        self.assertEqual([], failed("inplace", log(), left=[uc.COPY]))

    def test_each_fault_of_the_new_book_is_found(self):
        for fault in (dict(file=False), dict(pages=9), dict(wrong="page003.jpg"), dict(mark=False), dict(aiOff=False), dict(sizes=9), dict(seams=6), dict(joined=0)):
            for check in ("beside", "killed", "inplace"):
                self.assertEqual(1, len(failed(check, log(**fault), back=1, left=[uc.COPY])), (check, fault))

    def test_a_page_made_twice_a_changed_original_or_too_much_memory(self):
        self.assertEqual(1, len(failed("beside", log(n=10))))
        self.assertEqual(1, len(failed("beside", log(), same=False)))
        self.assertEqual(1, len(failed("beside", log(peak=uc.MAX_PEAK_MB + 1))))
        self.assertEqual(1, len(failed("killed", log(n=11), back=1)))

    def test_pauses_are_no_part_of_the_time(self):
        # 65 s of work against 60 foretold; with the pause it would be 80, still near; 40 is not.
        self.assertEqual([], failed("again", log(end=told("end", outcome="Done", seconds=560, paused=495))))
        self.assertEqual(1, len(failed("again", log(end=told("end", outcome="Done", seconds=40, paused=0)))))

    def test_coming_back_late_or_not_at_all(self):
        self.assertEqual(1, len(failed("killed", log(), back=uc.MAX_BACK_S + 1)))
        self.assertEqual(1, len(failed("inplace", log(), left=[uc.COPY, "." + uc.COPY + ".1.part"])))


class Figures(unittest.TestCase):
    def test_what_the_pages_took(self):
        text = "\n".join([told("plan", models="m", pages=10, kept=1, seconds=60.0, bytes=2_000_000), made(3), told("memory", page=1, nativePeakMb=640),
                          told("memory", page=2, nativePeakMb=700), END, told("check", **{**CHECK, "bytes": 3_000_000})])
        self.assertEqual(
            {"pages": 3, "encoderSecondsPerMp": 0.4, "modelSecondsPerMp": 0.683, "sizeAgainstEstimate": 1.5, "mostMemoryMb": 700, "pausedSeconds": 15},
            uc.figures(uc.parse(text)),
        )

    def test_a_log_cut_short_tells_less(self):
        self.assertEqual(
            {"pages": 0, "encoderSecondsPerMp": None, "modelSecondsPerMp": None, "sizeAgainstEstimate": None, "mostMemoryMb": None, "pausedSeconds": 0},
            uc.figures(uc.parse("nothing here")),
        )
        self.assertIsNone(uc.figures(uc.parse(told("plan", pages=1, kept=0, seconds=1, bytes=-1) + "\n" + told("check", **CHECK)))["sizeAgainstEstimate"])


if __name__ == "__main__":
    unittest.main()
