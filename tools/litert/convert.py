# /// script
# requires-python = ">=3.10,<3.13"
# dependencies = [
#     "tensorflow==2.20.0",
#     "numpy==2.2.6",
# ]
# ///
"""Converts an OpenComic AI compact v2 model's ncnn files to a LiteRT model (.tflite) for one tile size, for timing LiteRT beside ncnn on a device.

Run from the repository root:

    uv run tools/litert/convert.py [--model opencomic-ai-descreen-hard-compact-v2] [--tile 384] [--work <dir>]

Downloads the model's ncnn files as the app does (OpenComic AI's repository at the catalog's pinned commit) and checks their SHA-256. Rebuilds the network in TensorFlow with the same weights: 3x3 convolutions with PReLU, a pixel shuffle, and the input added back (enlarged by nearest neighbor for an upscaler). ncnn stores the weights in fp16; they are widened to fp32 unchanged. Writes `build/litert/<model>-<tile>.tflite`: input 1 x tile x tile x 3, RGB in 0..1, as ncnn reads a tile; output the model's scale times that.

Checks the .tflite with TensorFlow's interpreter against a NumPy run of the ncnn graph on a random tile; fails past a difference of 1e-3.

Not hosted: push the file to the device and pass it to the debug build's AI check (`--es engines gpu,litert --es tflite <file>`). The weights are OpenComic AI's (Oleguer Llopart Mora), CC BY 4.0.
"""
import argparse
import hashlib
import pathlib
import struct
import sys
import tempfile
import urllib.request

import numpy as np

COMMIT = '334cc9806f22110633989fe2e8f341872dfa5477'
BASE = f'https://raw.githubusercontent.com/ollm/opencomic-ai-models/{COMMIT}/models/'

# Catalog models of this layout: path under BASE, and the SHA-256 of the .param and the .bin (ModelCatalog.kt).
MODELS = {
    'opencomic-ai-descreen-hard-compact-v2': (
        'descreen/models/',
        '0c40c98b871c693facbd34d01f44753ef25a00bd76d4b150b3983a16307d178e',
        'a23ba0d45fb6497479c9c2a74ae3a032bf4ea75439b4bb72aabef92bbfba674c',
    ),
    'opencomic-ai-artifact-removal-compact-v2': (
        'artifact-removal/models/',
        '0c40c98b871c693facbd34d01f44753ef25a00bd76d4b150b3983a16307d178e',
        '319f91018d86181803ca9b51bbaeb954519f20d5028c9f6236b8010f4b91c500',
    ),
    'opencomic-ai-upscale-2x-compact-v2': (
        'upscale/models/',
        '7f14c50fc5a5ca3bd2c46aad97cd0cb0ca5d56e7774b12fbd7d90988fbfdd6c9',
        'f6266cfb0582a60e537bf157bd5a46d8aa022b7e72b098edffe589b7b6e322c0',
    ),
}
OUT = pathlib.Path('build/litert')

# ncnn's tags before a weight blob: fp16 values, or raw fp32 values.
FP16_TAG = 0x01306B47
FP32_TAG = 0


class Compact:
    """An SRVGGNetCompact network: convolutions ([out, in, 3, 3] weights, biases), a PReLU's slopes after each but the last, the pixel shuffle's scale."""

    def __init__(self, convs: list[tuple[np.ndarray, np.ndarray]], slopes: list[np.ndarray], scale: int):
        assert len(slopes) == len(convs) - 1, (len(convs), len(slopes))
        assert convs[-1][0].shape[0] == 3 * scale * scale
        self.convs = convs
        self.slopes = slopes
        self.scale = scale


def read_ncnn(param: str, blob: bytes) -> Compact:
    """The network of an ncnn .param text and its .bin: refuses any other layout."""
    convs, slopes, scale, at = [], [], 1, 0
    layers = [line.split() for line in param.splitlines()[2:] if line.strip()]
    types = [layer[0] for layer in layers]
    if types[:2] != ['Input', 'Split'] or types[-1] != 'BinaryOp' or 'PixelShuffle' not in types:
        raise ValueError(f'not a compact network: {types}')

    def floats(n: int, tagged: bool) -> np.ndarray:
        nonlocal at
        tag = FP32_TAG
        if tagged:
            tag = struct.unpack_from('<I', blob, at)[0]
            at += 4
        if tag == FP16_TAG:
            values = np.frombuffer(blob, '<f2', n, at).astype(np.float32)
            at += (n * 2 + 3) // 4 * 4
        elif tag == FP32_TAG:
            values = np.frombuffer(blob, '<f4', n, at).copy()
            at += n * 4
        else:
            raise ValueError(f'weights stored as tag {tag:#x}')
        return values

    channels = 3
    for layer in layers[2:]:
        kind = layer[0]
        params = dict(p.split('=', 1) for p in layer if '=' in p)
        if kind == 'Convolution':
            out, k = int(params['0']), int(params.get('1', 1))
            if k != 3 or params.get('4') != '1' or params.get('5') != '1' or params.get('2', '1') != '1' or params.get('3', '1') != '1':
                raise ValueError(f'unexpected convolution {layer}')
            w = floats(int(params['6']), True).reshape(out, channels, k, k)
            convs.append((w, floats(out, False)))
            channels = out
        elif kind == 'PReLU':
            slopes.append(floats(int(params['0']), False))
        elif kind == 'PixelShuffle':
            scale = int(params.get('0', 1))
            if params.get('1', '0') != '0':
                raise ValueError('pixel shuffle mode other than PyTorch\'s')
        elif kind == 'Interp':
            if params.get('0') != '1':
                raise ValueError('input enlarged other than by nearest neighbor')
        elif kind != 'BinaryOp' or params.get('0', '0') != '0':
            raise ValueError(f'unexpected layer {layer}')
    if at != len(blob):
        raise ValueError(f'{len(blob) - at} bytes of weights left over')
    return Compact(convs, slopes, scale)


def conv3x3(x: np.ndarray, w: np.ndarray, b: np.ndarray) -> np.ndarray:
    """[in, h, w] through a 3x3 convolution with zero padding of 1: [out, h, w]."""
    c, h, wd = x.shape
    padded = np.pad(x, ((0, 0), (1, 1), (1, 1)))
    windows = np.lib.stride_tricks.sliding_window_view(padded, (3, 3), axis=(1, 2))  # [c, h, w, 3, 3]
    cols = windows.transpose(1, 2, 0, 3, 4).reshape(h * wd, c * 9)
    return (cols @ w.reshape(w.shape[0], -1).T + b).T.reshape(w.shape[0], h, wd)


def reference(net: Compact, x: np.ndarray) -> np.ndarray:
    """[3, h, w] through the network as ncnn computes it (PyTorch's pixel shuffle): [3, h * scale, w * scale]."""
    y = x
    for i, (w, b) in enumerate(net.convs):
        y = conv3x3(y, w, b)
        if i < len(net.slopes):
            a = net.slopes[i][:, None, None]
            y = np.where(y >= 0, y, a * y)
    r = net.scale
    c, h, wd = y.shape
    y = y.reshape(3, r, r, h, wd).transpose(0, 3, 1, 4, 2).reshape(3, h * r, wd * r)
    return y + x.repeat(r, axis=1).repeat(r, axis=2)


def depth_to_space_order(scale: int, channels: int = 3) -> np.ndarray:
    """For each channel TensorFlow's depth-to-space reads ((i * scale + j) * channels + c), the PyTorch pixel shuffle's channel (c * scale^2 + i * scale + j) holding it."""
    return np.array([c * scale * scale + i * scale + j for i in range(scale) for j in range(scale) for c in range(channels)])


def keras_model(net: Compact, tile: int):
    import tensorflow as tf

    x = inp = tf.keras.Input((tile, tile, 3), batch_size=1, name='tile')
    last = len(net.convs) - 1
    for i, (w, b) in enumerate(net.convs):
        if i == last:
            order = depth_to_space_order(net.scale)
            w, b = w[order], b[order]
        conv = tf.keras.layers.Conv2D(w.shape[0], 3, padding='same')
        x = conv(x)
        conv.set_weights([w.transpose(2, 3, 1, 0), b])
        if i < len(net.slopes):
            prelu = tf.keras.layers.PReLU(shared_axes=[1, 2])
            x = prelu(x)
            prelu.set_weights([net.slopes[i].reshape(1, 1, -1)])
    if net.scale > 1:
        x = tf.keras.layers.Lambda(lambda t: tf.nn.depth_to_space(t, net.scale))(x)
        # One RESIZE_NEAREST_NEIGHBOR op, which LiteRT's GPU runs (UpSampling2D converts to TILE and RESHAPE).
        out = tile * net.scale
        skip = tf.keras.layers.Lambda(lambda t: tf.image.resize(t, (out, out), method='nearest'))(inp)
    else:
        skip = inp
    return tf.keras.Model(inp, tf.keras.layers.Add()([x, skip]))


def to_tflite(net: Compact, tile: int) -> bytes:
    import tensorflow as tf

    return tf.lite.TFLiteConverter.from_keras_model(keras_model(net, tile)).convert()


def check(tflite: bytes, net: Compact, tile: int) -> float:
    """The largest difference between the .tflite and [reference] on a random tile."""
    import tensorflow as tf

    x = np.random.default_rng(1).random((3, tile, tile), dtype=np.float32)
    interpreter = tf.lite.Interpreter(model_content=tflite)
    interpreter.allocate_tensors()
    interpreter.set_tensor(interpreter.get_input_details()[0]['index'], x.transpose(1, 2, 0)[None])
    interpreter.invoke()
    got = interpreter.get_tensor(interpreter.get_output_details()[0]['index'])[0].transpose(2, 0, 1)
    return float(np.abs(got - reference(net, x)).max())


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--model', default='opencomic-ai-descreen-hard-compact-v2', choices=sorted(MODELS))
    parser.add_argument('--tile', type=int, default=384, help='input tile size in pixels (default 384)')
    parser.add_argument('--work', type=pathlib.Path, help='folder for the downloads (default: temporary)')
    args = parser.parse_args()
    folder, param_sha, bin_sha = MODELS[args.model]
    work = args.work or pathlib.Path(tempfile.mkdtemp())
    work.mkdir(parents=True, exist_ok=True)
    files = {}
    for ext, digest in (('param', param_sha), ('bin', bin_sha)):
        target = work / f'{args.model}.{ext}'
        if not target.is_file():
            urllib.request.urlretrieve(f'{BASE}{folder}{args.model}.{ext}', target)
        files[ext] = target.read_bytes()
        if sha256(files[ext]) != digest:
            print(f'{target.name}: SHA-256 differs', file=sys.stderr)
            return 1
    net = read_ncnn(files['param'].decode(), files['bin'])
    tflite = to_tflite(net, args.tile)
    worst = check(tflite, net, args.tile)
    print(f'largest difference from the ncnn graph: {worst:.2e}')
    if worst > 1e-3:
        print('too far from the ncnn graph', file=sys.stderr)
        return 1
    OUT.mkdir(parents=True, exist_ok=True)
    out = OUT / f'{args.model}-{args.tile}.tflite'
    out.write_bytes(tflite)
    print(f'{out}: {len(tflite)} bytes, SHA-256 {sha256(tflite)}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
