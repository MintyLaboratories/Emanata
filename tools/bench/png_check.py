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

The synthetic pages are common ones in five sizes, 1, 2 and 4 bit ones, and one small page of each other kind of PNG
(KINDS): transparent and translucent ones, color keys, gray of 16 bits, interlaced.

Each page is decoded by both in turns, in the app's own process on its large cores (PngCheckService); a third turn adds
the copy the reader makes of the candidate's bitmap where a page is shown at its own size. results.jsonl in --out holds
what it told, after a line of how many synthetic pages were sent, verdicts.json the verdicts; a failed criterion makes
the script end with status 1. On the device only --device-dir, whose PNG pages of an earlier run are replaced, and the
app's own results file are written to.
"""
from __future__ import annotations

import argparse
import json
import shlex
import statistics
import struct
import subprocess
import sys
import tempfile
import time
import zlib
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

# What the candidate leaves to Android by design among the synthetic pages.
LEFT = "16-bit color"

# ---------------------------------------------------------------- the pages

GRAY, RGB, PALETTE, GRAY_ALPHA, RGBA = 0, 2, 3, 4, 6
CHANNELS = {GRAY: 1, RGB: 3, PALETTE: 1, GRAY_ALPHA: 2, RGBA: 4}
# Name, color type, bits per sample, with tRNS (a color key, or the alphas of a palette), interlaced.
KINDS = [
    *((f"gray-{bits}{'-key' if key else ''}", GRAY, bits, key, False) for bits in (1, 2, 4, 8, 16) for key in (False, True)),
    *((f"palette-{bits}{'-alpha' if alpha else ''}", PALETTE, bits, alpha, False) for bits in (1, 2, 4, 8) for alpha in (False, True)),
    ("rgb-8-key", RGB, 8, True, False),
    ("gray-alpha-8", GRAY_ALPHA, 8, False, False),
    ("gray-alpha-16", GRAY_ALPHA, 16, False, False),
    ("rgba-8", RGBA, 8, False, False),
    ("rgba-16", RGBA, 16, False, False),
    ("gray-1-interlaced", GRAY, 1, False, True),
    ("palette-4-alpha-interlaced", PALETTE, 4, True, True),
    ("rgba-8-interlaced", RGBA, 8, False, True),
]
# Neither a multiple of 8, so rows end within a byte.
KIND_SIZE = (603, 901)
ADAM7 = ((0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2))


def filtered(row: bytes, above: bytes, step: int, kind: int) -> bytes:
    """[row] after its filter byte, filtered by [kind]; [step] is the bytes of a pixel, at least 1."""
    left = bytes(step) + row
    if kind == 0:
        guess = bytes(len(row))
    elif kind == 1:
        guess = left
    elif kind == 2:
        guess = above
    elif kind == 3:
        guess = [(a + b) // 2 for a, b in zip(left, above)]
    else:
        guess = [min((abs(b - c), 0, a), (abs(a - c), 1, b), (abs(a + b - 2 * c), 2, c))[2] for a, b, c in zip(left, above, bytes(step) + above)]
    return bytes([kind]) + bytes((v - g) & 255 for v, g in zip(row, guess))


def packed(samples: list[int], depth: int) -> bytes:
    """A row of [samples] as PNG stores them."""
    if depth == 8:
        return bytes(samples)
    if depth == 16:
        return struct.pack(f">{len(samples)}H", *samples)
    each = 8 // depth
    samples = samples + [0] * (-len(samples) % each)
    return bytes(sum(v << (8 - depth * (k + 1)) for k, v in enumerate(samples[i:i + each])) for i in range(0, len(samples), each))


def png(w: int, h: int, color: int, depth: int, rows: list[list[int]], chunks: list[tuple[bytes, bytes]] = (), interlaced: bool = False) -> bytes:
    """A PNG of [rows] of samples, its rows filtered by each filter in turn; [chunks] come before the pixels."""
    n = CHANNELS[color]
    step = max(1, n * depth // 8)
    raw = bytearray()
    for x0, y0, dx, dy in ADAM7 if interlaced else ((0, 0, 1, 1),):
        above = None
        for i, samples in enumerate(rows[y0::dy]):
            row = packed(samples if dx == 1 else [v for x in range(x0, w, dx) for v in samples[n * x:n * x + n]], depth)
            raw += filtered(row, above or bytes(len(row)), step, i % 5)
            above = row

    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    head = struct.pack(">IIBBBBB", w, h, depth, color, 0, 0, int(interlaced))
    return b"\x89PNG\r\n\x1a\n" + b"".join(chunk(*c) for c in [(b"IHDR", head), *chunks, (b"IDAT", zlib.compress(bytes(raw), 6)), (b"IEND", b"")])


def kind_page(rgb: bytes, w: int, h: int, color: int, depth: int, trns: bool, interlaced: bool) -> bytes:
    """The page [rgb], 8-bit RGB, as a PNG of a kind: its alpha goes from clear to opaque, its color key is its commonest color."""
    most = (1 << depth) - 1

    def samples(x: int, y: int) -> tuple[int, ...]:
        at = 3 * (w * y + x)
        r, g, b = rgb[at:at + 3]
        # 16-bit samples get low bytes of their own.
        low = (x * 7 + y * 13) & 255 if depth == 16 else 0
        alpha = min(255, max(0, (x + y) * 320 // (w + h) - 32))
        if depth == 16:
            r, g, b, alpha = (v << 8 | low for v in (r, g, b, alpha))
        gray = (r * 299 + g * 587 + b * 114) // 1000
        if color in (GRAY, PALETTE):
            return ((gray * most + 127) // 255 if depth < 8 else gray,)
        return {RGB: (r, g, b), GRAY_ALPHA: (gray, alpha), RGBA: (r, g, b, alpha)}[color]

    pixels = [[samples(x, y) for x in range(w)] for y in range(h)]
    chunks = []
    if color == PALETTE:
        shades = [i * 255 // most for i in range(most + 1)]
        chunks.append((b"PLTE", bytes(v for s in shades for v in (s, 255 - s, s // 2))))
        if trns:
            # The last one opaque by being left out.
            chunks.append((b"tRNS", bytes(shades[:-1])))
    elif trns:
        key = statistics.mode(p for row in pixels for p in row)
        chunks.append((b"tRNS", struct.pack(f">{len(key)}H", *key)))
    return png(w, h, color, depth, [[v for p in row for v in p] for row in pixels], chunks, interlaced)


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
                    for bits in (1, 2, 4):
                        depth = ("-define", f"png:bit-depth={bits}")
                        save(f"gray-{bits}", "-colorspace", "Gray", *(("-threshold", "50%") if bits == 1 else ("-depth", bits)), "-define", "png:color-type=0", *depth)
                        save(f"palette-{bits}", *(("-threshold", "50%") if bits == 1 else ("-colors", 1 << bits)), "-define", "png:color-type=3", *depth)
                    save("rgba", prefix="PNG32:")
                    save("rgba-clear", "(", "-size", f"{w}x{h}", "gradient:white-black", ")", "-alpha", "off", "-compose", "CopyOpacity", "-composite", prefix="PNG32:")
                    save("rgb-paeth", "-define", "png:compression-filter=4", "-define", "png:compression-level=9", prefix="PNG24:")
                    save("rgb-interlaced", "-interlace", "PNG", prefix="PNG24:")
                    save("rgb16", "-depth", "16", prefix="PNG48:")
                    # Not stripped: with the color chunks ImageMagick writes.
                    magick(page, f"PNG24:{out / f'{name}-{w}-rgb-tagged.png'}")
        print("made", f"{w}x{h}", flush=True)
    w, h = KIND_SIZE
    with tempfile.TemporaryDirectory() as tmp:
        page = Path(tmp, "page.png")
        bench.render_page(w, h, w, page)
        rgb = subprocess.run(["magick", str(page), "-depth", "8", "rgb:-"], check=True, capture_output=True).stdout
    for name, *kind in KINDS:
        (out / f"kind-{name}.png").write_bytes(kind_page(rgb, w, h, *kind))
    print("made", len(KINDS), "kinds")


# ---------------------------------------------------------------- criteria


def parse(text: str) -> dict:
    """The results by kind of line, each a list in order."""
    found = {"sent": [], "source": [], "other": [], "check": [], "time": [], "memory": [], "cancel": [], "failed": []}
    for line in text.splitlines():
        if not line.strip().startswith("{"):
            continue
        o = json.loads(line)
        kind = next((k for k in found if k in o and (k != "failed" or "memory" not in o)), None)
        if kind:
            found[kind].append(o)
    return found


def typical(line: dict) -> bool:
    """True of a page of a common size, of 8 bits as most are: the others have the bound of any page alone."""
    return TYPICAL_PIXELS[0] <= line["w"] * line["h"] <= TYPICAL_PIXELS[1] and "8" in line["kind"].split()


def missing(f: dict) -> list[str]:
    """What was to be compared and was not."""
    seen = {kind: [line[kind].split("/")[0] for line in f[kind]] for kind in ("check", "time", "other")}
    told = [] if f["source"] else ["no source"]
    for s in f["source"]:
        n = str(s["source"])
        for kind in ("check", "time"):
            if s["pages"] == 0 or seen[kind].count(n) + seen["other"].count(n) != s["pages"]:
                told.append(f"source {n}: {kind} of {seen[kind].count(n)} of {s['pages']} pages")
    # The synthetic pages are source 0.
    if (sent := sum(s["sent"] for s in f["sent"])) and seen["check"].count("0") != sent:
        told.append(f"{seen['check'].count('0')} of {sent} pages sent")
    return told


def judge(f: dict) -> list[dict]:
    """Each criterion with whether the results meet it, and what they told."""
    absent = missing(f)
    left = [[c["check"], c["kind"], c["refused"]] for c in f["check"] if any(s["sent"] for s in f["sent"]) and c["check"].startswith("0/") and c["refused"] not in (None, LEFT)]
    taken = {c["check"] for c in f["check"] if c["taken"]}
    unequal = [c["check"] for c in f["check"] if not c["equal"]]
    ratios = [t["ratio"] for t in f["time"] if typical(t) and t["time"] in taken]
    median = round(statistics.median(ratios), 3) if ratios else None
    slowest, slowest_shown = (max(f["time"], key=lambda t: t[key], default=None) for key in ("ratio", "shownRatio"))
    invalid = [t["time"] for t in f["time"] if not t["valid"]]
    checks = [
        ("it ran to its end without a failure", not f["failed"], [o["failed"] for o in f["failed"]]),
        ("no page was left out", not absent, absent or len(f["check"])),
        ("the candidate took each synthetic page it is to take", not left, left),
        ("the pages of both are equal", bool(f["check"]) and not unequal, unequal),
        ("every timing is valid", bool(f["time"]) and not invalid, invalid),
        (f"typical pages take at most {MOST_TYPICAL:.0%} of the time at the median", median is not None and median <= MOST_TYPICAL, median),
        (f"no page takes over {MOST_ANY:.0%} of the time", slowest is not None and slowest["ratio"] <= MOST_ANY,
         slowest and [slowest["time"], slowest["kind"], slowest["ratio"]]),
        (f"nor over {MOST_ANY:.0%} shown at its own size, which copies its bitmap", slowest_shown is not None and slowest_shown["shownRatio"] <= MOST_ANY,
         slowest_shown and [slowest_shown["time"], slowest_shown["kind"], slowest_shown["shownRatio"]]),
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
        shell("mkdir", "-p", folder)
        shell("find", folder, "-maxdepth", "1", "-name", "*.png", "-delete")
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
          "--ei", "pages", str(max(args.pages, len(pages))), "--ei", "reps", str(args.reps), "--ei", "gap", str(args.gap), "--es", "cores", args.cores)
    end = time.time() + args.timeout
    while not any(line.rstrip().endswith(": done") for line in bench.adb("logcat", "-d", "-s", "PngCheck:*", capture=True).splitlines()):
        if time.time() > end:
            raise SystemExit("timed out")
        time.sleep(2)
    sent = json.dumps({"sent": len(pages)}) + "\n"
    (out / "results.jsonl").write_text(sent + bench.adb("exec-out", "cat", RESULTS, capture=True), encoding="utf-8")
    report(args)


def report(args) -> None:
    """Judges the results kept in --out, tells each page's figures, and keeps the verdicts."""
    out = Path(args.out)
    f = parse((out / "results.jsonl").read_text(encoding="utf-8"))
    checks = {c["check"]: c for c in f["check"]}
    memory = {m["memory"]: m for m in f["memory"] if "platform" in m}
    print(f"{'page':>7} {'kind':<18} {'size':>10} {'Android':>9} {'candidate':>9} {'ratio':>6} {'shown':>6} {'CPU ms':>13} {'peak MB, and shown':>19}")
    for t in f["time"]:
        a, b, m, c = t["platform"], t["libdeflate"], memory.get(t["time"]), checks.get(t["time"], {})
        print(f"{t['time']:>7} {t['kind']:<18} {t['w']:>5}x{t['h']:<4} {a['wallMs']['median']:>9} {b['wallMs']['median']:>9} {t['ratio']:>6} {t['shownRatio']:>6}"
              f" {a['cpuMs']['median']:>6}/{b['cpuMs']['median']:<6}"
              + (f" {m['platform']['peakMb']:>5.0f}/{m['libdeflate']['peakMb']:.0f}/{m['shown']['peakMb']:.0f}" if m else "")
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
    p.add_argument("--pages", type=int, default=60, help="PNG pages taken of each source; all synthetic ones are")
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
