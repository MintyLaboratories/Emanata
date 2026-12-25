"""Writes JPEG 2000 test fixtures with Pillow's OpenJPEG, an encoder independent of the app.

Run by hand from the repository root when the fixture set changes:
    uv run --no-project --with pillow python tools/jp2-fixtures.py
With the path of OpenJPEG's opj_compress as argument, those whose components differ in
resolution too, which Pillow cannot write.
Synthetic patterns only. The tests read their headers (OpenJPEG does not load on the JVM).
"""
import pathlib
import subprocess
import sys
import tempfile

from PIL import Image

OUT = pathlib.Path("app/src/test/resources/jp2")


def make(mode, w, h, pixel):
    im = Image.new(mode, (w, h))
    im.putdata([pixel(x, y) for y in range(h) for x in range(w)])
    return im


def rgba(x, y):
    return (x * 5) & 0xFF, (y * 9) & 0xFF, (x * 3 + y * 7) & 0xFF, (x * 11 + 40) & 0xFF


def gray16(x, y):
    return (x * 1500 + y * 900) & 0xFFFF


def gray(x, y):
    return (x * 6 + y * 4) & 0xFF


def rgb(x, y):
    return (x * 4) & 0xFF, (y * 4) & 0xFF, (x ^ y) & 0xFF


FIXTURES = {
    # One resolution level: no level to skip.
    "levels0-gray.j2k": (make("L", 33, 21, gray), dict(num_resolutions=1, irreversible=False, no_jp2=True)),
    # Odd sides, an alpha channel (a fourth component), two levels.
    "odd-rgba.jp2": (make("RGBA", 45, 29, rgba), dict(num_resolutions=3, irreversible=True)),
    # 16 bits per sample, three levels.
    "gray16.jp2": (make("I;16", 31, 19, gray16), dict(num_resolutions=4, irreversible=False)),
    # Four 32 x 32 tiles, three levels.
    "tiled.jp2": (make("RGB", 64, 48, rgb), dict(num_resolutions=4, irreversible=True, tile_size=(32, 32))),
}

for name, (image, options) in FIXTURES.items():
    image.save(OUT / name, "JPEG2000", **options)

# The tiled image cut short: whole headers, missing data. OpenJPEG's strict mode, its default, refuses it.
tiled = (OUT / "tiled.jp2").read_bytes()
(OUT / "tiled-cut.jp2").write_bytes(tiled[: len(tiled) * 2 // 3])

# Per component, how many pixels across and rows down one sample stands for.
UNEVEN = {
    "chroma-420.j2k": [(1, 1), (2, 2), (2, 2)],
    "alpha-half.jp2": [(1, 1), (1, 1), (1, 1), (2, 2)],
    "gray-alpha-half.j2k": [(1, 1), (2, 2)],
}


def planes(w, h, steps):
    for c, (across, down) in enumerate(steps):
        cw, ch = -(-w // across), -(-h // down)
        yield bytes((40 + 50 * c + x * 60 // cw + y * 30 // ch) & 0xFF for y in range(ch) for x in range(cw))


for name, steps in UNEVEN.items() if len(sys.argv) > 1 else ():
    with tempfile.TemporaryDirectory() as folder:
        raw = pathlib.Path(folder, "planes.raw")
        raw.write_bytes(b"".join(planes(64, 48, steps)))
        layout = f"64,48,{len(steps)},8,u@" + ":".join(f"{a}x{d}" for a, d in steps)
        subprocess.run([sys.argv[1], "-i", raw, "-o", OUT / name, "-F", layout, "-n", "3", "-mct", "0"], check=True)

for path in sorted(OUT.glob("*")):
    print(path.name, path.stat().st_size)
