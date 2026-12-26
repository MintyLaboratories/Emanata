"""Writes the de-JPEG parity fixtures (app/src/test/resources/dejpeg): a generated page as JPEG, its decode, and reference.py's output.

Run by hand from the repository root when the filter changes: py tools/dejpeg/fixtures.py (numpy, scipy, opencv-python, Pillow).
The page: a soft gradient, a grain field, ink strokes, hatching and a lettered balloon; JPEG quality 50, 4:2:0.
The test feeds the decode (PNG) and the JPEG's tables to the app's filter and compares with the reference (PNG), one per
variant: page-q50-reference.png ("keep"), page-q50-<variant>.png for the shipped ones.
page-q50.jxl is that JPEG as Compact makes it, and page-q50-jxl-decoded.png its pixels, by libjxl 0.12's tools:
cjxl page-q50.jpg page-q50.jxl --lossless_jpeg=1 -e 7; djxl page-q50.jxl page-q50-jxl-decoded.png (saved again without its metadata).
"""
import io
import pathlib
import sys

import cv2
import numpy as np
from PIL import Image

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import reference  # noqa: E402

OUT = pathlib.Path("app/src/test/resources/dejpeg")
W, H, QUALITY = 200, 152, 50


def page() -> np.ndarray:
    rng = np.random.default_rng(886)
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    img = np.stack([200 + 40 * xx / W, 180 - 30 * yy / H, 140 + 60 * yy / H], -1)
    grain = cv2.GaussianBlur(rng.normal(0, 22, (H, W)).astype(np.float32), (0, 0), 0.7)
    field = (xx < W * 0.55) & (yy > H * 0.45)
    img[field] = np.array([215, 200, 120], np.float32) + grain[field, None] * np.array([1.0, 0.95, 0.6], np.float32)
    img = np.clip(img, 0, 255).astype(np.uint8)
    ink = (20, 20, 24)
    cv2.ellipse(img, (int(W * 0.75), int(H * 0.3)), (34, 26), 0, 0, 360, (250, 250, 250), -1, cv2.LINE_AA)
    cv2.ellipse(img, (int(W * 0.75), int(H * 0.3)), (34, 26), 0, 0, 360, ink, 2, cv2.LINE_AA)
    cv2.putText(img, "HEY!", (int(W * 0.66), int(H * 0.34)), cv2.FONT_HERSHEY_SIMPLEX, 0.5, ink, 1, cv2.LINE_AA)
    pts = np.array([[8, 20], [40, 6], [70, 50], [110, 60]], np.int32)
    cv2.polylines(img, [pts], False, ink, 3, cv2.LINE_AA)
    for i in range(7):
        cv2.line(img, (int(W * 0.62) + 6 * i, int(H * 0.6)), (int(W * 0.7) + 8 * i, int(H * 0.95)), ink, 1, cv2.LINE_AA)
    cv2.line(img, (int(W * 0.1), int(H * 0.98)), (int(W * 0.5), int(H * 0.5)), ink, 2, cv2.LINE_AA)
    return img


def main() -> None:
    OUT.mkdir(parents=True, exist_ok=True)
    buf = io.BytesIO()
    Image.fromarray(page()).save(buf, "JPEG", quality=QUALITY, subsampling=2)
    (OUT / "page-q50.jpg").write_bytes(buf.getvalue())
    jpg = Image.open(io.BytesIO(buf.getvalue()))
    qy = np.array(jpg.quantization[0], np.float32).reshape(8, 8)
    decoded = np.asarray(jpg.convert("RGB"))
    Image.fromarray(decoded).save(OUT / "page-q50-decoded.png", optimize=True)
    for variant, name in (("keep", "reference"), ("half", "half"), ("manga", "manga"), ("smooth", "smooth")):
        out = reference.ycc2rgb(reference.clean(reference.rgb2ycc(decoded), True, qy, variant))
        if reference.VARIANTS[variant][5]:
            out = reference.stretch(out)
        Image.fromarray(out).save(OUT / f"page-q50-{name}.png", optimize=True)


if __name__ == "__main__":
    main()
