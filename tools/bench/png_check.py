"""Compares the candidate PNG decoder (libdeflate and libspng) with Android's on a device, against the bound
for adopting it, set beforehand (CRITERIA).

Run from the repository root with Python 3.10+ (standard library only):

    py tools/bench/png_check.py make --out <dir>               # synthetic pages (needs magick)
    py tools/bench/png_check.py run --out <dir>                # all of it on them
    py tools/bench/png_check.py run --out <dir> --from /storage/emulated/0/<folder or .cbz>,...
    py tools/bench/png_check.py judge --out <dir>              # the kept results again, no device

Install a bench build first (`./gradlew assembleBench`): in a debug build nothing is valid. The screen must be on
and unlocked, the device cool. `--from` names folders, ZIPs or CBZs on the device to take PNG pages from besides
the synthetic ones; results tell their pages by number alone.

Each page is decoded by both in turns, in the app's own process on its large cores (PngCheckService). results.jsonl
in --out holds what it told, verdicts.json the verdicts; a failed criterion makes the script end with status 1.
On the device only --device-dir and the app's own results file are written to.
"""
from __future__ import annotations

import argparse
import json
import shlex
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import bench

SERVICE = f"{bench.PACKAGE}/minty.emanata.debug.PngCheckService"
LIBRARY = f"{bench.PACKAGE}/minty.emanata.ui.ListActivity"
RESULTS = f"/storage/emulated/0/Android/data/{bench.PACKAGE}/files/bench/png.jsonl"
PAGES = "png-pages"

# The bound: on typical pages, 1000x1500 to 2000x3000, the candidate's median time against Android's...
MOST_TYPICAL = 0.85
# ...and on any page.
MOST_ANY = 1.05
TYPICAL_PIXELS = (1000 * 1500, 2000 * 3000)

# ---------------------------------------------------------------- the pages


def make(args) -> None:
    out = Path(args.out) / PAGES
    out.mkdir(parents=True, exist_ok=True)

    def magick(*args) -> None:
        subprocess.run(["magick", *map(str, args)], check=True)

    for w, h in ((500, 750), (1000, 1500), (1400, 2000), (2000, 3000), (4000, 6000)):
        with tempfile.TemporaryDirectory() as tmp:
            # As scanned, with grain, and as drawn, with flat colors.
            scan, flat, art = Path(tmp, "scan.png"), Path(tmp, "flat.png"), Path(tmp, "art.mvg")
            bench.render_page(w, h, w, scan)
            art.write_text(bench.page_art(w, h, w + 1))
            magick("-size", f"{w}x{h}", "gradient:white-#c0d0e0", "-draw", f"@{art}", "-depth", "8", "-strip", f"PNG24:{flat}")
            for name, page in (("scan", scan), ("flat", flat)):
                def save(kind: str, *how: str, prefix: str = "") -> None:
                    magick(page, *how, "-strip", f"{prefix}{out / f'{name}-{w}-{kind}.png'}")

                save("rgb", prefix="PNG24:")
                save("gray", "-colorspace", "Gray", "-define", "png:color-type=0", "-define", "png:bit-depth=8")
                save("palette", "-colors", "256", prefix="PNG8:")
                if w == 1400:
                    save("rgba", prefix="PNG32:")
                    save("rgb-paeth", "-define", "png:compression-filter=4", "-define", "png:compression-level=9", prefix="PNG24:")
                    save("rgb-interlaced", "-interlace", "PNG", prefix="PNG24:")
                    save("rgb16", "-depth", "16", prefix="PNG48:")
                    # Not stripped: with the color chunks ImageMagick writes.
                    magick(page, f"PNG24:{out / f'{name}-{w}-rgb-tagged.png'}")
        print("made", f"{w}x{h}", flush=True)


# ---------------------------------------------------------------- criteria


def parse(text: str) -> dict:
    """The results by kind of line, each a list in order."""
    found = {"check": [], "time": [], "memory": [], "cancel": [], "failed": []}
    for line in text.splitlines():
        if not line.strip().startswith("{"):
            continue
        o = json.loads(line)
        kind = next((k for k in found if k in o and (k != "failed" or "memory" not in o)), None)
        if kind:
            found[kind].append(o)
    return found


def typical(line: dict) -> bool:
    return TYPICAL_PIXELS[0] <= line["w"] * line["h"] <= TYPICAL_PIXELS[1]


def judge(f: dict) -> list[dict]:
    """Each criterion with whether the results meet it, and what they told."""
    taken = {c["check"] for c in f["check"] if c["taken"]}
    unequal = [c["check"] for c in f["check"] if not c["equal"]]
    ratios = [t["ratio"] for t in f["time"] if typical(t) and t["time"] in taken]
    median = round(statistics.median(ratios), 3) if ratios else None
    slowest = max(f["time"], key=lambda t: t["ratio"], default=None)
    invalid = [t["time"] for t in f["time"] if not t["valid"]]
    checks = [
        ("it ran to its end without a failure", not f["failed"] and len(f["check"]) == len(f["time"]) > 0, [o["failed"] for o in f["failed"]] or len(f["time"])),
        ("the pages of both are equal", bool(f["check"]) and not unequal, unequal),
        ("every timing is valid", bool(f["time"]) and not invalid, invalid),
        (f"typical pages take at most {MOST_TYPICAL:.0%} of the time at the median", median is not None and median <= MOST_TYPICAL, median),
        (f"no page takes over {MOST_ANY:.0%} of the time", slowest is not None and slowest["ratio"] <= MOST_ANY,
         slowest and [slowest["time"], slowest["kind"], slowest["ratio"]]),
    ]
    return [{"criterion": name, "pass": bool(ok), "found": found} for name, ok, found in checks]


# ---------------------------------------------------------------- the device


def shell(*cmd: str, check: bool = True) -> str:
    return bench.adb("shell", " ".join(shlex.quote(c) for c in cmd), capture=True, check=check)


def run(args) -> None:
    out = Path(args.out)
    if refusal := bench.battery_refusal(bench.battery_level(), args.min_battery):
        raise SystemExit(refusal)
    sources = [s for s in args.sources.split(",") if s]
    pages = sorted((out / PAGES).glob("*.png"))
    if pages:
        folder = f"{args.device_dir}/{PAGES}"
        shell("rm", "-f", *(f"{folder}/{p.name}" for p in pages))
        shell("mkdir", "-p", folder)
        bench.adb("push", *map(str, pages), folder)
        sources.insert(0, folder)
    if not sources:
        raise SystemExit("no pages: run make, or name some with --from")
    # The library in front: the app runs on every core.
    shell("am", "start", "-W", "--windowingMode", "1", "-n", LIBRARY)
    time.sleep(5)
    shell("rm", "-f", RESULTS)
    bench.adb("logcat", "-c")
    shell("am", "start-foreground-service", "-n", SERVICE, "--es", "do", args.checks, "--es", "from", ",".join(sources),
          "--ei", "pages", str(args.pages), "--ei", "reps", str(args.reps), "--ei", "gap", str(args.gap), "--es", "cores", args.cores)
    end = time.time() + args.timeout
    while not any(line.rstrip().endswith(": done") for line in bench.adb("logcat", "-d", "-s", "PngCheck:*", capture=True).splitlines()):
        if time.time() > end:
            raise SystemExit("timed out")
        time.sleep(2)
    (out / "results.jsonl").write_text(bench.adb("exec-out", "cat", RESULTS, capture=True), encoding="utf-8")
    report(args)


def report(args) -> None:
    """Judges the results kept in --out, tells each page's figures, and keeps the verdicts."""
    out = Path(args.out)
    f = parse((out / "results.jsonl").read_text(encoding="utf-8"))
    checks = {c["check"]: c for c in f["check"]}
    memory = {m["memory"]: m for m in f["memory"] if "platform" in m}
    print(f"{'page':>7} {'kind':<18} {'size':>10} {'Android':>9} {'candidate':>9} {'ratio':>6} {'CPU ms':>13} {'peak MB':>11}")
    for t in f["time"]:
        a, b, m, c = t["platform"], t["libdeflate"], memory.get(t["time"]), checks.get(t["time"], {})
        print(f"{t['time']:>7} {t['kind']:<18} {t['w']:>5}x{t['h']:<4} {a['wallMs']['median']:>9} {b['wallMs']['median']:>9} {t['ratio']:>6}"
              f" {a['cpuMs']['median']:>6}/{b['cpuMs']['median']:<6}"
              + (f" {m['platform']['peakMb']:>5.0f}/{m['libdeflate']['peakMb']:<5.0f}" if m else "")
              + (f" refused: {c['refused']}" if c.get("refused") else "") + ("" if c.get("equal", True) else " NOT EQUAL"))
    if stopped := [c["afterMs"] for c in f["cancel"] if c["canceled"]]:
        print(f"canceled: {len(stopped)} of {len(f['cancel'])} pages, after {max(stopped)} ms at most")
    verdicts = judge(f)
    for v in verdicts:
        print(f"  {'pass' if v['pass'] else 'FAIL'}  {v['criterion']} ({v['found']})")
    (out / "verdicts.json").write_text(json.dumps(verdicts, indent=1))
    if any(not v["pass"] for v in verdicts):
        sys.exit(1)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(required=True)
    p = commands.add_parser("make", help="make the synthetic pages")
    p.set_defaults(go=make)
    p.add_argument("--out", required=True)
    p = commands.add_parser("run", help="compare the decoders on the device")
    p.set_defaults(go=run)
    p.add_argument("--out", required=True)
    p.add_argument("--from", dest="sources", default="", help="folders, ZIPs or CBZs on the device, by commas")
    p.add_argument("--checks", default="check,time,memory,cancel")
    p.add_argument("--pages", type=int, default=60, help="PNG pages taken of each source")
    p.add_argument("--reps", type=int, default=9)
    p.add_argument("--gap", type=int, default=0, help="ms of rest before each timed decode")
    p.add_argument("--cores", default="big", choices=("big", "any", "prime"))
    p.add_argument("--device-dir", default=bench.DEVICE_DIR)
    p.add_argument("--timeout", type=float, default=3600, help="seconds the run may take")
    p.add_argument("--min-battery", type=int, default=bench.MIN_BATTERY)
    p = commands.add_parser("judge", help="judge the results kept in --out again")
    p.set_defaults(go=report)
    p.add_argument("--out", required=True)
    args = parser.parse_args()
    args.go(args)


if __name__ == "__main__":
    main()
