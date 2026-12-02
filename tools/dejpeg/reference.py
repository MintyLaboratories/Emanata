"""Reference of Quick JPEG cleanup (DeJpeg, version 2) in numpy, for the app's parity test.

Luma: mean of 16 shifted 8 x 8 DCTs dropping AC below 0.4 x step -> 7 x 7 bilateral (range 1.5 x mean of the
four lowest-frequency steps, spatial 2.5) -> blended into the decoded luma by a weight M -> each coefficient
back into the step the file stored. M = max(edge, flat):
- edge: 1 within 3 px (square) of a pixel whose step to a 4-neighbor, on a 5 x 5 box blur of the decoded luma,
  is at least 20; then a 5 x 5 box blur.
- flat: 1 where the 7 x 7 standard deviation of the shifted-DCT luma is at most 3, 0 from 8, linear between.
Chroma follows the cleaned luma by a guided filter (radius 1, eps 64 subsampled / 16 full).
Box and max filters repeat the image's edge rows and columns.
"""
import cv2
import numpy as np
from scipy.fft import dctn, idctn

SPP_THRESHOLD, SHIFTS = 0.4, [(y, x) for y in (0, 2, 4, 6) for x in (0, 2, 4, 6)]
RANGE, SPATIAL, DIAMETER = 1.5, 2.5, 7
EDGE_BLUR, EDGE_STEP, EDGE_REACH, EDGE_FEATHER = 2, 20.0, 3, 2
FLAT_RADIUS, FLAT_LOW, FLAT_HIGH = 3, 3.0, 8.0


def _blocks(p):
    h, w = p.shape
    return p.reshape(h // 8, 8, w // 8, 8).transpose(0, 2, 1, 3)


def _unblocks(b):
    nh, nw = b.shape[:2]
    return b.transpose(0, 2, 1, 3).reshape(nh * 8, nw * 8)


def _pad8(p):
    h, w = p.shape
    return np.pad(p, ((0, (-h) % 8), (0, (-w) % 8)), mode="edge"), h, w


def dct8(p):
    return dctn(_blocks(p - 128), axes=(-2, -1), norm="ortho")


def idct8(c):
    return _unblocks(idctn(c, axes=(-2, -1), norm="ortho")) + 128


def qstep(Q):
    return float(np.mean(Q[:2, :2]))


def shifted_dct(p, Q):
    pp, h, w = _pad8(p.astype(np.float32))
    pp = np.pad(pp, 8, mode="reflect")
    acc = np.zeros_like(pp)
    cnt = np.zeros_like(pp)
    T = (SPP_THRESHOLD * Q).astype(np.float32)
    for dy, dx in SHIFTS:
        hh, ww = pp.shape[0] - 8, pp.shape[1] - 8
        c = dct8(pp[dy:dy + hh, dx:dx + ww])
        dc = c[..., 0, 0].copy()
        c = np.where(np.abs(c) < T, 0, c)
        c[..., 0, 0] = dc
        acc[dy:dy + hh, dx:dx + ww] += idct8(c)
        cnt[dy:dy + hh, dx:dx + ww] += 1
    return (acc / np.maximum(cnt, 1))[8:8 + h, 8:8 + w]


def project(p, p_jpeg, Q):
    a, h, w = _pad8(p.astype(np.float32))
    b, _, _ = _pad8(p_jpeg.astype(np.float32))
    k = np.rint(dct8(b) / Q)
    return idct8(np.clip(dct8(a), (k - 0.5) * Q, (k + 0.5) * Q))[:h, :w]


def box(m, r):
    return cv2.boxFilter(m, -1, (2 * r + 1, 2 * r + 1), borderType=cv2.BORDER_REPLICATE)


def edge_weight(y0):
    b = box(y0, EDGE_BLUR)
    dx = np.abs(np.diff(b, axis=1))
    dy = np.abs(np.diff(b, axis=0))
    s = np.zeros_like(b)
    s[:, :-1] = np.maximum(s[:, :-1], dx)
    s[:, 1:] = np.maximum(s[:, 1:], dx)
    s[:-1] = np.maximum(s[:-1], dy)
    s[1:] = np.maximum(s[1:], dy)
    m = (s >= EDGE_STEP).astype(np.float32)
    k = np.ones((2 * EDGE_REACH + 1,) * 2, np.uint8)
    return box(cv2.dilate(m, k, borderType=cv2.BORDER_REPLICATE), EDGE_FEATHER)


def flat_weight(ys):
    m = box(ys, FLAT_RADIUS)
    sd = np.sqrt(np.maximum(box(ys * ys, FLAT_RADIUS) - m * m, 0))
    return np.clip((FLAT_HIGH - sd) / (FLAT_HIGH - FLAT_LOW), 0, 1).astype(np.float32)


def guided(I, p, r, eps):
    def b(x):
        return cv2.boxFilter(x, -1, (2 * r + 1, 2 * r + 1), borderType=cv2.BORDER_REFLECT)
    mI, mp = b(I), b(p)
    a = (b(I * p) - mI * mp) / (b(I * I) - mI * mI + eps)
    return b(a) * I + b(mp - a * mI)


def clean_luma(y0, Qy):
    y0 = y0.astype(np.float32)
    ys = shifted_dct(y0, Qy)
    yb = cv2.bilateralFilter(ys.astype(np.float32), DIAMETER, RANGE * qstep(Qy), SPATIAL)
    m = np.maximum(edge_weight(y0), flat_weight(ys))
    return project(y0 + m * (yb - y0), y0, Qy)


def clean(ycc, subsampled, Qy):
    """ycc: float32 H x W x 3 JFIF YCbCr of the decoded page; Qy: the file's 8 x 8 luma steps (natural order)."""
    y = clean_luma(ycc[..., 0], Qy)
    out = ycc.copy()
    out[..., 0] = y
    for ch in (1, 2):
        out[..., ch] = guided(y.astype(np.float32), ycc[..., ch].astype(np.float32), 1, 64.0 if subsampled else 16.0)
    return out


def rgb2ycc(rgb):
    rgb = rgb.astype(np.float32)
    r, g, b = rgb[..., 0], rgb[..., 1], rgb[..., 2]
    return np.stack([0.299 * r + 0.587 * g + 0.114 * b, -0.168736 * r - 0.331264 * g + 0.5 * b + 128,
                     0.5 * r - 0.418688 * g - 0.081312 * b + 128], -1)


def ycc2rgb(ycc):
    y, cb, cr = ycc[..., 0], ycc[..., 1] - 128, ycc[..., 2] - 128
    return np.clip(np.rint(np.stack([y + 1.402 * cr, y - 0.344136 * cb - 0.714136 * cr, y + 1.772 * cb], -1)), 0, 255).astype(np.uint8)
