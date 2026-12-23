"""Checks Convert > Upscale on a device with a debug build, against pass criteria set beforehand (CRITERIA).

Run from the repository root with Python 3.10+ (standard library only):

    py tools/bench/upscale_check.py make --out <dir>             # the synthetic book (needs magick)
    py tools/bench/upscale_check.py run --out <dir>              # every check, in order; about 45 pages upscaled
    py tools/bench/upscale_check.py run --out <dir> --checks beside,killed --models <id,id>
    py tools/bench/upscale_check.py judge --out <dir>            # the kept logs again, no device

The book has 10 pages: eight of 1000x1500, two of them one picture cut in two, one wide page and one
of 3000x4500, whose 2x would pass 32 MP and which stays as it is without a fallback upscaler.
The models must be downloaded already. The screen must be on and unlocked; nothing else may be queued.

Checks:
  beside    a new book beside the original
  again     the same once more: its time against what was foretold from the first
  resume    canceled after 5 pages, then asked for again
  killed    the app stopped after 4 pages, then opened
  inplace   a copy, replaced

Each check's log is kept in --out as <check>.log, its verdicts in verdicts.json, what its pages took
in figures.json (told, not judged). With several devices connected, ANDROID_SERIAL names the one. A failed criterion
makes the script end with status 1. On the device only --device-dir is written to; before each check
the app is stopped, and what it kept of Upscale runs not finished is deleted.
"""
from __future__ import annotations

import argparse
import json
import re
import shlex
import sys
import tempfile
import time
import zipfile
from pathlib import Path

import bench

SERVICE = f"{bench.PACKAGE}/minty.emanata.debug.CompactCheckService"
LIBRARY = f"{bench.PACKAGE}/minty.emanata.ui.ListActivity"
BOOK = "synth-upscale.cbz"
UPSCALED = "synth-upscale (upscaled).cbz"
COPY = "synth-upscale-copy.cbz"
# The catalog's default 2x upscaler.
MODELS = "waifu2x-upconv7-2x"
CHECKS = ("beside", "again", "resume", "killed", "inplace")

# The most a page may take on top of what the app held before, one page at a time: a 32 MP
# result (128 MB), the encoder beside it (390 MB on a PC) and the models.
MAX_PEAK_MB = 1000
# How far a second run may be from its estimate, pauses aside.
MAX_OFF = 0.3
# From opening the app to the run going on.
MAX_BACK_S = 30

# ---------------------------------------------------------------- the book


def make(args) -> None:
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        t = Path(tmp)
        pages = []
        for n, (w, h) in enumerate([(1000, 1500)] * 2 + [(2000, 1500)] + [(1000, 1500)] * 4 + [(2000, 1500), (3000, 4500)]):
            png = t / f"art{n}.png"
            bench.render_page(w, h, 7000 + n, png)
            if n == 2:
                # One picture, cut into two pages.
                for x in (0, 1000):
                    half = t / f"half{x}.png"
                    bench.run(["magick", str(png), "-crop", f"1000x1500+{x}+0", "+repage", str(half)])
                    pages.append(half)
            else:
                pages.append(png)
        with zipfile.ZipFile(out / BOOK, "w", zipfile.ZIP_STORED) as z:
            for i, png in enumerate(pages):
                jpg = t / f"page{i + 1:03}.jpg"
                bench.encode(png, "jpeg", jpg)
                z.write(jpg, jpg.name)
    print("packed", out / BOOK)


# ---------------------------------------------------------------- reading a log

MADE = re.compile(r"page made: (\d+)x(\d+), models (\d+) ms, encoder (\d+) ms, (\d+) to (\d+) bytes")
REPORT = re.compile(r"upscale (plan|pause|memory|end|check) (\{.*\})\s*$")


def parse(log: str) -> dict:
    """What a log tells: each page `made`, and each kind of report, all in order."""
    found = {"made": [], "plan": [], "pause": [], "memory": [], "end": [], "check": []}
    for line in log.splitlines():
        if m := MADE.search(line):
            w, h, models, encoder, before, after = map(int, m.groups())
            found["made"].append({"mp": w * h / 1e6, "models": models, "encoder": encoder, "before": before, "after": after})
        elif m := REPORT.search(line):
            found[m.group(1)].append(json.loads(m.group(2)))
    return found


# ---------------------------------------------------------------- criteria


def new_book(f: dict) -> list[tuple[str, bool, object]]:
    """What every finished new book must be."""
    c = f["check"][-1] if f["check"] else {}
    return [
        ("the new book is there with every page", c.get("file") is True and c.get("pages") == c.get("expected") == 10, c.get("pages")),
        ("every page has the size its models make", c.get("wrong") == "", c.get("wrong")),
        ("it is marked, and read without AI", c.get("mark") is True and c.get("aiOff") is True, [c.get("mark"), c.get("aiOff")]),
        ("no page size is left to read", c.get("sizes") == 10, c.get("sizes")),
        # 9 neighbors, less the two of the wide page.
        ("the seams of its portrait pages are known", c.get("seams") == 7, c.get("seams")),
        ("the picture cut in two is joined", (c.get("joined") or 0) >= 1, c.get("joined")),
    ]


def enlarged(f: dict) -> int:
    plan = f["plan"][0]
    return plan["pages"] - plan["kept"]


def beside(f: dict, facts: dict) -> list:
    peak = max((m["nativePeakMb"] for m in f["memory"]), default=None)
    return new_book(f) + [
        ("each page to enlarge was made once", len(f["made"]) == enlarged(f), len(f["made"])),
        ("only the large page was kept", f["plan"][0]["kept"] == 1, f["plan"][0]["kept"]),
        ("the original is byte for byte the same", facts["same"], facts["same"]),
        (f"no page took over {MAX_PEAK_MB} MB", peak is not None and peak <= MAX_PEAK_MB, peak),
    ]


def again(f: dict, facts: dict) -> list:
    end = f["end"][-1] if f["end"] else {"seconds": 0, "paused": 0}
    took, told = end["seconds"] - end["paused"], f["plan"][0]["seconds"]
    off = abs(took - told) / took if took > 0 else None
    return [(f"its time was foretold within {MAX_OFF:.0%}", off is not None and off <= MAX_OFF, {"told": round(told), "took": took})]


def resume(f: dict, facts: dict) -> list:
    return new_book(f) + [
        ("it was canceled first", f["end"][0]["outcome"] in ("Canceled", "told") and len(f["end"]) == 2, [e["outcome"] for e in f["end"]]),
        ("no page was made twice", len(f["made"]) == enlarged(f), len(f["made"])),
        ("the original is byte for byte the same", facts["same"], facts["same"]),
    ]


def killed(f: dict, facts: dict) -> list:
    # The page finished as the app stopped may not have been kept.
    return new_book(f) + [
        (f"it went on within {MAX_BACK_S} s of opening the app", facts["back"] is not None and facts["back"] <= MAX_BACK_S, facts["back"]),
        ("no page finished before was made again", enlarged(f) <= len(f["made"]) <= enlarged(f) + 1, len(f["made"])),
        ("the original is byte for byte the same", facts["same"], facts["same"]),
    ]


def inplace(f: dict, facts: dict) -> list:
    return new_book(f) + [
        ("the new book took the copy's place", facts["left"] == [COPY], facts["left"]),
    ]


CRITERIA = {"beside": beside, "again": again, "resume": resume, "killed": killed, "inplace": inplace}


def judge(check: str, log: str, facts: dict) -> list[dict]:
    """Each criterion of [check] with whether its log and [facts] meet it, and what they told."""
    f = parse(log)
    if not f["plan"]:
        return [{"criterion": "the run was planned", "pass": False, "found": None}]
    return [{"criterion": name, "pass": bool(ok), "found": found} for name, ok, found in CRITERIA[check](f, facts)]


def figures(f: dict) -> dict:
    """What a run's pages took, to set the app's own guesses by; None where the log does not tell."""
    mp = sum(m["mp"] for m in f["made"])
    told = f["plan"][0].get("bytes") if f["plan"] else None
    size = f["check"][-1].get("bytes") if f["check"] else None
    return {
        "pages": len(f["made"]),
        "encoderSecondsPerMp": round(sum(m["encoder"] for m in f["made"]) / 1000 / mp, 3) if mp else None,
        "modelSecondsPerMp": round(sum(m["models"] for m in f["made"]) / 1000 / mp, 3) if mp else None,
        "sizeAgainstEstimate": round(size / told, 2) if size and told and told > 0 else None,
        "mostMemoryMb": max((m["nativePeakMb"] for m in f["memory"]), default=None),
        "pausedSeconds": sum(e["paused"] for e in f["end"]),
    }


# ---------------------------------------------------------------- the device


def shell(*cmd: str, check: bool = True) -> str:
    return bench.adb("shell", " ".join(shlex.quote(c) for c in cmd), capture=True, check=check)


def read_log() -> str:
    return bench.adb("logcat", "-d", "-s", "CompactCheck:*", "UpscaleWork:*", "AndroidRuntime:E", capture=True)


def service(do: str, path: str, args, *more: str) -> None:
    shell("am", "start-foreground-service", "-n", SERVICE, "--es", "do", do, "--es", "path", path, "--es", "models", args.models, *more)


def wait(done, timeout_s: float, what: str) -> float:
    """Seconds until [done] of the log; ends the script past [timeout_s]."""
    start = time.time()
    while not done(read_log()):
        if time.time() - start > timeout_s:
            raise SystemExit(f"timed out waiting for {what}")
        time.sleep(1)
    return time.time() - start


def ends(n: int):
    return lambda log: sum(line.rstrip().endswith(": done") for line in log.splitlines()) >= n


def digest(path: str) -> str:
    return shell("sha256sum", path).split()[0]


def run_check(check: str, args) -> dict:
    """Runs [check]; what the device tells beside its log."""
    folder = args.device_dir
    book = f"{folder}/{BOOK}"
    shell("am", "force-stop", bench.PACKAGE)
    shell("rm", "-f", f"{folder}/{UPSCALED}", f"{folder}/{COPY}")
    # Pages and runs a check that failed left behind.
    shell("run-as", bench.PACKAGE, "rm", "-rf", "no_backup/upscaled-pages", "files/upscale-runs", check=False)
    # The library in front: the app runs at its full pace.
    shell("am", "start", "-W", "--windowingMode", "1", "-n", LIBRARY)
    before = digest(book)
    bench.adb("logcat", "-c")
    facts: dict = {}
    if check in ("beside", "again"):
        service("upscale", book, args)
        wait(ends(1), args.timeout, "the run")
    elif check == "resume":
        service("upscale", book, args, "--ei", "stop", "5")
        wait(ends(1), args.timeout, "the cancel")
        service("upscale", book, args)
        wait(ends(2), args.timeout, "the run")
    elif check == "killed":
        service("upscale", book, args)
        wait(lambda log: len(parse(log)["made"]) >= 4, args.timeout, "four pages")
        shell("am", "force-stop", bench.PACKAGE)
        time.sleep(2)
        made = len(parse(read_log())["made"])
        shell("am", "start", "-W", "--windowingMode", "1", "-n", LIBRARY)
        facts["back"] = round(wait(lambda log: len(parse(log)["made"]) > made, args.timeout, "the next page"), 1)
        service("upscaled", book, args)
        wait(ends(1), args.timeout, "the run")
    elif check == "inplace":
        copy = f"{folder}/{COPY}"
        shell("cp", book, copy)
        service("upscale", copy, args, "--ez", "inplace", "true")
        wait(ends(1), args.timeout, "the run")
        facts["left"] = [name for name in shell("ls", "-A", folder).splitlines() if name.startswith(("synth-upscale-copy", "."))]
    facts["same"] = digest(book) == before
    return facts


def run(args) -> None:
    out = Path(args.out)
    checks = args.checks.split(",")
    if unknown := set(checks) - set(CHECKS):
        raise SystemExit(f"unknown checks: {', '.join(sorted(unknown))}")
    if refusal := bench.battery_refusal(bench.battery_level(), args.min_battery):
        raise SystemExit(refusal)
    bench.adb("shell", "mkdir", "-p", args.device_dir)
    bench.adb("push", str(out / BOOK), f"{args.device_dir}/{BOOK}")
    for check in checks:
        facts = run_check(check, args)
        (out / f"{check}.log").write_text(read_log(), encoding="utf-8")
        (out / f"{check}.facts.json").write_text(json.dumps(facts))
    report(args)


def report(args) -> None:
    """Judges the logs kept in --out, tells each page's figures, and keeps the verdicts."""
    out = Path(args.out)
    verdicts = {}
    told = {}
    for check in CHECKS:
        log = out / f"{check}.log"
        if not log.exists():
            continue
        text = log.read_text(encoding="utf-8")
        f = parse(text)
        verdicts[check] = judge(check, text, json.loads((out / f"{check}.facts.json").read_text()))
        told[check] = figures(f)
        print(f"\n{check}")
        for m in f["made"]:
            print(f"  {m['mp']:5.1f} MP: models {m['models'] / 1000:.1f} s, encoder {m['encoder'] / 1000 / m['mp']:.2f} s/MP, {m['after'] / m['before']:.2f}x the bytes")
        print("  " + ", ".join(f"{name} {value}" for name, value in told[check].items()))
        for v in verdicts[check]:
            print(f"  {'pass' if v['pass'] else 'FAIL'}  {v['criterion']} ({v['found']})")
    (out / "verdicts.json").write_text(json.dumps(verdicts, indent=1))
    (out / "figures.json").write_text(json.dumps(told, indent=1))
    if any(not v["pass"] for vs in verdicts.values() for v in vs):
        sys.exit(1)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(required=True)
    p = commands.add_parser("make", help="make the synthetic book")
    p.set_defaults(go=make)
    p.add_argument("--out", required=True)
    p = commands.add_parser("run", help="run the checks on the device")
    p.set_defaults(go=run)
    p.add_argument("--out", required=True)
    p.add_argument("--checks", default=",".join(CHECKS))
    p.add_argument("--models", default=MODELS, help="model ids in step order")
    p.add_argument("--device-dir", default=bench.DEVICE_DIR)
    p.add_argument("--timeout", type=float, default=3600, help="seconds a run may take")
    p.add_argument("--min-battery", type=int, default=bench.MIN_BATTERY)
    p = commands.add_parser("judge", help="judge the logs kept in --out again")
    p.set_defaults(go=report)
    p.add_argument("--out", required=True)
    args = parser.parse_args()
    args.go(args)


if __name__ == "__main__":
    main()
