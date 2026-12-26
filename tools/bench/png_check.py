"""Compares the candidate PNG decoder (libdeflate and libspng) with Android's on a device, against the bound
for adopting it (`judge`). It gets the kinds of PNG the app gives it; `--kinds all` gives it every one.

Run from the repository root with Python 3.10+ (standard library only):

    py tools/bench/png_check.py make --out <dir>               # synthetic pages (needs magick)
    py tools/bench/png_check.py run --out <dir>                # all of it on them
    py tools/bench/png_check.py run --out <dir> --from /storage/emulated/0/<folder or .cbz>,...
    py tools/bench/png_check.py run --out <dir> --kinds all    # also the kinds the app leaves to Android
    py tools/bench/png_check.py judge --out <dir>              # the kept results again, no device

Manga is what most PNG pages are, so gray pages (`gray_pages`) are judged on their own and first: the candidate is
adopted only if they take at most MOST_TYPICAL of the time at the median and none of them but one longer than Android's,
shown at its own size or not. Longer is SLOWER_MS or more. That and the one page were settled after the first run. One it
leaves to Android is slower by what it took to refuse it, which is timed by itself: two whole decodes vary by more.
Neither color pages nor, where `--from` names pages, synthetic ones make up for slow gray ones, nor other gray pages for
those of 8-bit gray, the commonest kind.

Install a bench build first (`./gradlew assembleBench`): in a debug build nothing is valid. The screen must be on
and unlocked, the device cool. `--from` names folders, ZIPs or CBZs on the device to take PNG pages from besides
the synthetic ones; results tell their pages by number alone.

The synthetic pages are manga pages as drawn and as scanned, stored as gray of 1 to 8 bits, gray with alpha and RGB, by
the settings common tools use (`make_manga`), some with a color profile; common color pages in five sizes, 1, 2 and 4
bit ones; and one small page of each other kind of PNG (KINDS): transparent and translucent ones, color keys, gray of
16 bits, interlaced.

Each page is decoded by both in turns, in the app's own process on its large cores (PngCheckService); a third turn adds
the copy the reader makes of the candidate's bitmap where a page is shown at its own size. results.jsonl in --out holds
what it told, after a line of how many synthetic pages were sent, verdicts.json the verdicts; a failed criterion makes
the script end with status 1. On the device only --device-dir, whose PNG pages of an earlier run are replaced, and the
app's own results file are written to.
"""
from __future__ import annotations

import argparse
import json
import math
import random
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

# The bound: on gray pages, and on typical color pages, 1000x1500 to 2000x3000, the candidate's median time against Android's...
MOST_TYPICAL = 0.85
# ...and on any page...
MOST_ANY = 1.05
# ...and on any gray page, taken or left to Android.
MOST_GRAY = 1.0
# ...where a page is slower only when it takes this many ms longer too, and one alone does not decide.
SLOWER_MS = 1.0
BUT_ONE = f" and {SLOWER_MS:g} ms more, but for one"
TYPICAL_PIXELS = (1000 * 1500, 2000 * 3000)

# What the candidate refuses by design among the synthetic pages...
LEFT = "16-bit color"
# ...and the kinds the app leaves to Android by their header ("kind"), these among them: PngPages.faster.
KINDS_LEFT = (("gray+alpha", "8"), ("gray+alpha", "16"), ("palette", "8"), ("RGB", "16"), ("RGBA", "16"))

# Why it leaves a page with a color profile to Android: RGB the platform converts, an unusual color space, or a kind it takes no profile for.
PROFILE_REFUSALS = ("profile", "color space", "chunk iCCP")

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


def magick(*args) -> None:
    subprocess.run(["magick", *map(str, args)], check=True)


# ---------------------------------------------------------------- manga pages


def tone(pitch: int, dark: float) -> list[bytes]:
    """A square of screentone, [pitch] pixels a side: black dots at 45 degrees, [dark] of it black, with soft edges."""
    radius = pitch * math.sqrt(dark / (2 * math.pi))
    dots = [(x * pitch, y * pitch) for x in (0, 1) for y in (0, 1)] + [(pitch / 2, pitch / 2)]

    def at(x: int, y: int) -> int:
        far = min(math.hypot(x - a, y - b) for a, b in dots) - radius
        return round(255 * min(1.0, max(0.0, far + 0.5)))

    return [bytes(at(x, y) for x in range(pitch)) for y in range(pitch)]


def manga_art(w: int, h: int, seed: int) -> tuple[list[bytearray], str]:
    """A manga page of [w] x [h]: its rows with the tones, and the ink over them as MVG."""
    rnd = random.Random(seed)
    s = h / 2000
    rows = [bytearray(b"\xff" * w) for _ in range(h)]
    art = [f"viewbox 0 0 {w} {h}", "stroke-linejoin round"]

    def ink(stroke: float, fill: str = "none") -> None:
        art.append(f"fill {fill} stroke black stroke-width {max(1.0, stroke * s):.1f}")

    def draw_panel(x0: int, y0: int, x1: int, y1: int) -> None:
        def inside(x: float, y: float) -> str:
            return f"{min(x1, max(x0, round(x)))},{min(y1, max(y0, round(y)))}"

        for i in range(rnd.randint(2, 4)):
            # The first behind all of the panel at times, darker downward; the others in ovals.
            all_of_it = i == 0 and rnd.random() < 0.5
            pitch, dark = rnd.choice((3, 4, 5, 6, 8, 11)), rnd.uniform(0.08, 0.5)
            shades = [tone(pitch, dark * (0.4 + 0.2 * k if all_of_it else 1)) for k in range(4 if all_of_it else 1)]
            cx, cy, rx, ry = rnd.randint(x0, x1), rnd.randint(y0, y1), rnd.uniform(60, 260) * s, rnd.uniform(60, 260) * s
            for y in range(y0, y1) if all_of_it else range(max(y0, round(cy - ry)), min(y1, round(cy + ry))):
                half = w if all_of_it else rx * math.sqrt(max(0.0, 1 - ((y - cy) / ry) ** 2))
                a, b = max(x0, round(cx - half)), min(x1, round(cx + half))
                if a < b:
                    shade = shades[(y - y0) * len(shades) // (y1 - y0)][y % pitch]
                    rows[y][a:b] = (shade * (w // pitch + 1))[a:b]
        # Lines of speed or focus.
        fx, fy = rnd.uniform(x0, x1), rnd.uniform(y0, y1)
        ink(1.5)
        for _ in range(rnd.randint(20, 70)):
            turn, near = rnd.uniform(0, 2 * math.pi), rnd.uniform(0.3, 0.7)
            dx, dy = math.cos(turn) * (x1 - x0), math.sin(turn) * (y1 - y0)
            art.append(f"line {inside(fx + near * dx, fy + near * dy)} {inside(fx + dx, fy + dy)}")
        # Figures: curves, some filled black or white.
        for _ in range(rnd.randint(6, 14)):
            ink(rnd.uniform(2, 6), rnd.choice(("none", "none", "white", "black")))
            cx, cy, r = rnd.randint(x0, x1), rnd.randint(y0, y1), rnd.uniform(30, 170) * s
            points = [inside(cx + rnd.uniform(-r, r), cy + rnd.uniform(-r, r)) for _ in range(7)]
            art.append(f"path 'M {points[0]} C {' '.join(points[1:7])}'")
        # A bubble with columns of text.
        bw, bh = (x1 - x0) * rnd.uniform(0.2, 0.4), (y1 - y0) * rnd.uniform(0.3, 0.5)
        bx, by = rnd.uniform(x0, x1 - bw), rnd.uniform(y0, y1 - bh)
        ink(3, "white")
        art.append(f"ellipse {bx + bw / 2:.0f},{by + bh / 2:.0f} {bw / 2:.0f},{bh / 2:.0f} 0,360")
        ink(2)
        glyph = 22 * s
        for column in range(int(bw * 0.6 / (glyph * 1.4))):
            for row in range(int(bh * 0.6 / (glyph * 1.1))):
                gx, gy = bx + bw * 0.2 + column * glyph * 1.4, by + bh * 0.2 + row * glyph * 1.1
                for _ in range(4):
                    art.append(f"line {gx + rnd.random() * glyph:.1f},{gy + rnd.random() * glyph:.1f} {gx + rnd.random() * glyph:.1f},{gy + rnd.random() * glyph:.1f}")
        ink(6)
        art.append(f"rectangle {x0},{y0} {x1},{y1}")

    # Wider than high: two pages side by side.
    leaves = 2 if w > h else 1
    margin, gutter = round(70 * s), round(24 * s)
    for leaf in range(leaves):
        left, right = w * leaf // leaves + margin, w * (leaf + 1) // leaves - margin
        lines = rnd.randint(3, 4)
        high = (h - 2 * margin - (lines - 1) * gutter) // lines
        for line in range(lines):
            columns = rnd.randint(1, 3)
            wide = (right - left - (columns - 1) * gutter) // columns
            for column in range(columns):
                x, y = left + column * (wide + gutter), margin + line * (high + gutter)
                draw_panel(x, y, x + wide, y + high)
    return rows, "\n".join(art)


# How each gray page is stored: as ImageMagick is told, its color type and bits.
STORED = {
    "gray-8": (("-colorspace", "Gray", "-depth", "8"), GRAY, 8),
    "gray-4": (("-colorspace", "Gray", "+dither", "-posterize", "16", "-depth", "4"), GRAY, 4),
    "gray-2": (("-colorspace", "Gray", "+dither", "-posterize", "4", "-depth", "2"), GRAY, 2),
    "gray-1": (("-colorspace", "Gray", "-threshold", "50%"), GRAY, 1),
    "gray-alpha": (("-colorspace", "Gray", "-depth", "8", "-alpha", "set"), GRAY_ALPHA, 8),
    "rgb": (("-depth", "8"), RGB, 8),
}
# zlib level, strategy (0: default, 1: filtered) and row filter (5: the one that seems best for each row, as libpng
# picks it above 4 bits); of several, the smallest file is kept, as PNG optimizers do.
SETTINGS = {
    "default": ((6, 0, 5),),
    "best": ((9, 0, 5),),
    "optimized": ((9, 0, 0), (9, 1, 0), (9, 0, 5), (9, 1, 5)),
}
MANGA_SIZES = ((1000, 1500), (1400, 2000), (2000, 3000), (2800, 2000))
# The size also stored in every way by every setting, and with color profiles.
MANGA_ALL = (1400, 2000)


def save_gray(page: Path, stored: str, settings: str, out: Path) -> None:
    """[page] as a PNG [stored] so, compressed by [settings]."""
    how, color, depth = STORED[stored]
    tries = []
    for level, strategy, chosen in SETTINGS[settings]:
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp, "page.png")
            # Rows of less than 8 bits stay unfiltered, but for optimizers' tries.
            magick(page, *how, "-strip", *(v for name, value in (
                ("color-type", color), ("bit-depth", depth), ("compression-level", level), ("compression-strategy", strategy),
                ("compression-filter", 0 if depth < 8 and len(SETTINGS[settings]) == 1 else chosen),
            ) for v in ("-define", f"png:{name}={value}")), file)
            tries.append(file.read_bytes())
    data = min(tries, key=len)
    if (data[25], data[24]) != (color, depth) or b"tRNS" in data[:data.index(b"IDAT")]:
        raise SystemExit(f"{out.name}: stored as color type {data[25]} of {data[24]} bits, or with a color key")
    out.write_bytes(data)


def icc(space: bytes, curve: list[int], primaries: tuple = ()) -> bytes:
    """An ICC display profile of [space] with one tone [curve]: a gamma in 1/256, or a table; of RGB, its [primaries] under D50."""
    def xyz(*v: float) -> bytes:
        return b"XYZ " + bytes(4) + struct.pack(">3i", *(round(a * 65536) for a in v))

    trc = b"curv" + struct.pack(f">2I{len(curve)}H", 0, len(curve), *curve)
    trc += bytes(-len(trc) % 4)
    white = xyz(0.9642, 1.0, 0.8249)
    tags = [(b"wtpt", white), *((name, xyz(*v)) for name, v in zip((b"rXYZ", b"gXYZ", b"bXYZ"), primaries))]
    tags += [(name, trc) for name in ((b"rTRC", b"gTRC", b"bTRC") if primaries else (b"kTRC",))]
    at = 132 + 12 * len(tags)
    table = struct.pack(">I", len(tags))
    for name, data in tags:
        table += name + struct.pack(">2I", at, len(data))
        at += len(data)
    head = struct.pack(">2I", at, 0) + b"\x02\x10\x00\x00mntr" + space + b"XYZ " + bytes(12) + b"acsp" + bytes(28) + white[8:] + bytes(48)
    return head + table + b"".join(data for _, data in tags)


def srgb_curve() -> list[int]:
    levels = [i / 1023 for i in range(1024)]
    return [round(65535 * (v / 12.92 if v <= 0.04045 else ((v + 0.055) / 1.055) ** 2.4)) for v in levels]


def dot_gain() -> list[int]:
    """Gray for print whose dots grow by 20% of a page in the midtones, as image editors tag scans."""
    inks = [1 - i / 255 for i in range(256)]
    return [round(65535 * (1 - ink - 0.8 * ink * (1 - ink))) for ink in inks]


def with_profile(data: bytes, profile: bytes) -> bytes:
    """The PNG [data] with [profile] after its header, under the longest name there may be: libpng drops chunks of less
    than 92 bytes, and these profiles hold no text as real ones do."""
    chunk = b"iCCP" + b"p" * 79 + b"\0\0" + zlib.compress(profile)
    return data[:33] + struct.pack(">I", len(chunk) - 4) + chunk + struct.pack(">I", zlib.crc32(chunk)) + data[33:]


SRGB_PRIMARIES = ((0.43607, 0.22249, 0.01392), (0.38515, 0.71687, 0.09708), (0.14307, 0.06061, 0.71410))
# Name, the page it is put in, the profile.
PROFILED = [
    ("gamma", "gray-8", lambda: icc(b"GRAY", [563])),
    ("dot-gain", "gray-8", lambda: icc(b"GRAY", dot_gain())),
    ("srgb", "gray-8", lambda: icc(b"GRAY", srgb_curve())),
    ("gamma", "gray-4", lambda: icc(b"GRAY", [563])),
    ("srgb", "rgb", lambda: icc(b"RGB ", srgb_curve(), SRGB_PRIMARIES)),
]


def make_manga(out: Path) -> None:
    """Gray pages: line art, screentones of several pitches and black areas, as drawn and as scanned (askew, soft, with
    noise and black borders), stored in each way of STORED, most by the default settings alone."""
    for w, h in MANGA_SIZES:
        with tempfile.TemporaryDirectory() as tmp:
            tones, art, drawn, scanned = (Path(tmp, name) for name in ("tones.pgm", "art.mvg", "drawn.png", "scanned.png"))
            rows, ink = manga_art(w, h, w + h)
            tones.write_bytes(b"P5 %d %d 255\n" % (w, h) + b"".join(rows))
            art.write_text(ink)
            magick(tones, "-draw", f"@{art}", "-alpha", "off", "-colorspace", "Gray", "-depth", "8", "-strip", drawn)
            magick("-seed", w, drawn, "-virtual-pixel", "black", "-distort", "SRT", "0.4", "-blur", "0x0.6", "+level", "5%,96%",
                   "-fill", "black", "-draw", f"rectangle 0,0 {w // 60},{h}", "-draw", f"rectangle 0,{h - h // 90} {w},{h}",
                   "-alpha", "off", "-attenuate", "0.25", "+noise", "Gaussian", "-colorspace", "Gray", "-depth", "8", "-strip", scanned)
            for look, page in (("drawn", drawn), ("scanned", scanned)):
                for stored in STORED:
                    for settings in SETTINGS:
                        if settings == "default" or stored in ("gray-8", "rgb") or (w, h) == MANGA_ALL:
                            save_gray(page, stored, settings, out / f"manga-{look}-{w}-{stored}-{settings}.png")
                for name, stored, profile in PROFILED if (w, h) == MANGA_ALL else ():
                    data = (out / f"manga-{look}-{w}-{stored}-default.png").read_bytes()
                    (out / f"manga-{look}-{w}-{stored}-icc-{name}.png").write_bytes(with_profile(data, profile()))
        print("made manga", f"{w}x{h}", flush=True)


def make(args) -> None:
    out = Path(args.out) / PAGES
    out.mkdir(parents=True, exist_ok=True)
    make_manga(out)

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


def is_sent(f: dict, page: str) -> bool:
    """True of a synthetic page: those are source 0 when there are any."""
    return any(s["sent"] for s in f["sent"]) and page.startswith("0/")


def gray_pages(f: dict) -> dict[str, list[dict]]:
    """The timings of pages whose pixels are all gray, whatever they are stored as, but not of 16 bits: synthetic ones and one's own."""
    gray = {c["check"] for c in f["check"] if c.get("gray")}
    groups = {"synthetic": [], "own": []}
    for t in f["time"]:
        if t["time"] in gray and "16" not in t["kind"].split():
            groups["synthetic" if is_sent(f, t["time"]) else "own"].append(t)
    return {name: times for name, times in groups.items() if times}


def middle(times: list[dict], key: str = "ratio") -> float:
    return round(statistics.median(t[key] for t in times), 3)


def share(t: dict, key: str = "ratio") -> float:
    """The candidate's time over Android's: of a page left to Android, Android's and the time to refuse it, to a whole percent."""
    if (tried := t.get("triedMs")) is None:
        return t[key]
    return round(1 + tried / max(t["platform"]["wallMs"]["median"], 0.01), 2)


def lost(t: dict, key: str = "ratio") -> float:
    """The ms the candidate took longer than Android: of a page left to Android, the time to refuse it."""
    if (tried := t.get("triedMs")) is not None:
        return tried
    return round((t[key] - 1) * t["platform"]["wallMs"]["median"], 2)


def none_slower(criterion: str, times: list[dict], most: float, key: str = "ratio") -> dict:
    """[criterion]: at most one page takes over [most] of Android's time and SLOWER_MS more. Found: those that do, else the slowest."""
    worst = sorted(([t["time"], t["kind"], share(t, key), lost(t, key)] for t in times), key=lambda p: -p[2])
    slower = [p for p in worst if p[2] > most and p[3] >= SLOWER_MS]
    return {"criterion": criterion + BUT_ONE, "found": slower or worst[:1], "pass": bool(worst) and len(slower) <= 1}


def judge_gray(f: dict) -> list[dict]:
    """The criteria of gray pages alone. Those the candidate left to Android are in the median too: it gains nothing on them."""
    groups = gray_pages(f)
    medians = {name: middle(times) for name, times in groups.items()}
    # The commonest kind, which others could carry.
    medians |= {f"{name} gray 8": middle(plain) for name, times in groups.items() if (plain := [t for t in times if t["kind"].split()[:2] == ["gray", "8"]])}

    every = [t for times in groups.values() for t in times]
    return [
        {"criterion": f"gray pages take at most {MOST_TYPICAL:.0%} of the time at the median", "found": medians,
         "pass": bool(medians) and max(medians.values()) <= MOST_TYPICAL},
        none_slower(f"no gray page takes over {MOST_GRAY:.0%} of the time", every, MOST_GRAY),
        none_slower(f"no gray page takes over {MOST_GRAY:.0%} shown at its own size, which copies its bitmap,", every, MOST_GRAY, "shownRatio"),
    ]


def profiles(f: dict) -> str | None:
    """How many of one's own pages have a color profile, and were left to Android for it; None without own pages."""
    own = [c for c in f["check"] if not is_sent(f, c["check"])]
    if not own:
        return None
    having = [c for c in own if c.get("profiled")]
    left = [c for c in having if c["refused"] in PROFILE_REFUSALS]
    return f"your pages: {len(own)}, with a color profile {len(having)}, left to Android for it {len(left)} ({sum(bool(c.get('gray')) for c in left)} gray)"


def left_by_design(c: dict) -> bool:
    """True of a page the candidate did not take because of its kind, one that is to be left."""
    return c["refused"] == LEFT or c["refused"] == "kind" and tuple(c["kind"].split()[:2]) in KINDS_LEFT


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
    """Each criterion with whether the results meet it, and what they told; those of gray pages first."""
    absent = missing(f)
    left = [[c["check"], c["kind"], c["refused"]] for c in f["check"] if is_sent(f, c["check"]) and c["refused"] is not None and not left_by_design(c)]
    taken = {c["check"] for c in f["check"] if c["taken"]}
    unequal = [c["check"] for c in f["check"] if not c["equal"]]
    gray = {t["time"] for times in gray_pages(f).values() for t in times}
    ratios = [t["ratio"] for t in f["time"] if typical(t) and t["time"] in taken and t["time"] not in gray]
    median = round(statistics.median(ratios), 3) if ratios else None
    invalid = [t["time"] for t in f["time"] if not t["valid"]]
    checks = [
        ("it ran to its end without a failure", not f["failed"], [o["failed"] for o in f["failed"]]),
        ("no page was left out", not absent, absent or len(f["check"])),
        ("the candidate took each synthetic page it is to take", not left, left),
        ("the pages of both are equal", bool(f["check"]) and not unequal, unequal),
        ("every timing is valid", bool(f["time"]) and not invalid, invalid),
        (f"typical color pages take at most {MOST_TYPICAL:.0%} of the time at the median", median is not None and median <= MOST_TYPICAL, median),
    ]
    return judge_gray(f) + [{"criterion": name, "pass": bool(ok), "found": found} for name, ok, found in checks] + [
        none_slower(f"no page takes over {MOST_ANY:.0%} of the time", f["time"], MOST_ANY),
        none_slower(f"nor over {MOST_ANY:.0%} shown at its own size, which copies its bitmap,", f["time"], MOST_ANY, "shownRatio"),
    ]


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
          "--ei", "pages", str(max(args.pages, len(pages))), "--ei", "reps", str(args.reps), "--ei", "gap", str(args.gap), "--es", "cores", args.cores, "--es", "kinds", args.kinds)
    end = time.time() + args.timeout
    while not any(line.rstrip().endswith(": done") for line in bench.adb("logcat", "-d", "-s", "PngCheck:*", capture=True).splitlines()):
        if time.time() > end:
            raise SystemExit("timed out")
        time.sleep(2)
    sent = json.dumps({"sent": len(pages)}) + "\n"
    (out / "results.jsonl").write_text(sent + bench.adb("exec-out", "cat", RESULTS, capture=True), encoding="utf-8")
    report(args)


def report(args) -> None:
    """Judges the results kept in --out, gray pages first, tells each page's figures, and keeps the verdicts."""
    out = Path(args.out)
    f = parse((out / "results.jsonl").read_text(encoding="utf-8"))
    verdicts = judge(f)
    adopted = all(v["pass"] for v in verdicts)

    def tell(lines: list[dict]) -> None:
        for v in lines:
            print(f"  {'pass' if v['pass'] else 'FAIL'}  {v['criterion']} ({v['found']})")

    gray = verdicts[:len(judge_gray(f))]
    print(f"gray pages: {'pass' if all(v['pass'] for v in gray) else 'FAIL'}")
    tell(gray)
    for name, times in gray_pages(f).items():
        for kind in sorted({t["kind"] for t in times}):
            of_kind = [t for t in times if t["kind"] == kind]
            print(f"  {name:<9} {kind:<18} {len(of_kind):>4} pages: median {middle(of_kind)}, slowest {max(t['ratio'] for t in of_kind)};"
                  f" shown at their own size {middle(of_kind, 'shownRatio')}, {max(t['shownRatio'] for t in of_kind)}")
    print(f"the candidate: {'adopt it' if adopted else 'do not adopt it'}")
    if told := profiles(f):
        print(told)
    print()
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
    tell(verdicts)
    (out / "verdicts.json").write_text(json.dumps(verdicts, indent=1))
    if not adopted:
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
    p.add_argument("--kinds", default="app", choices=("app", "all"), help="the kinds of PNG the candidate gets: those the app gives it, or all")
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
