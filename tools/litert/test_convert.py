"""Tests of convert.py's ncnn reader and NumPy reference (NumPy only): py -m unittest discover tools/litert"""
import struct
import unittest

import numpy as np

import convert


def blob(net: convert.Compact) -> bytes:
    """ncnn's .bin of [net]: each convolution's weights fp16 behind their tag, biases and slopes raw fp32."""
    out = bytearray()
    for i, (w, b) in enumerate(net.convs):
        half = w.astype('<f2').tobytes()
        out += struct.pack('<I', convert.FP16_TAG) + half + bytes(-len(half) % 4) + b.astype('<f4').tobytes()
        if i < len(net.slopes):
            out += net.slopes[i].astype('<f4').tobytes()
    return bytes(out)


def param(net: convert.Compact) -> str:
    lines = ['Input in0 0 1 in0', 'Split splitncnn_0 1 2 in0 1 2']
    for i, (w, _) in enumerate(net.convs):
        lines.append(f'Convolution conv_{i} 1 1 a b 0={w.shape[0]} 1=3 4=1 5=1 6={w.size}')
        if i < len(net.slopes):
            lines.append(f'PReLU prelu_{i} 1 1 b a 0={w.shape[0]}')
    lines.append(f'PixelShuffle pixelshuffle_0 1 1 a b 0={net.scale}')
    if net.scale > 1:
        lines.append(f'Interp upsample_nearest_0 1 1 2 c 0=1 1={net.scale}.0 2={net.scale}.0')
    lines.append('BinaryOp add_0 2 1 b c out0')
    return '\n'.join(['7767517', f'{len(lines)} {len(lines) + 1}'] + lines) + '\n'


def tiny(scale: int, seed: int = 0) -> convert.Compact:
    rng = np.random.default_rng(seed)
    # fp16-exact weights, so they read back unchanged.
    w = lambda *s: rng.standard_normal(s).astype(np.float16).astype(np.float32) * 0.5
    return convert.Compact([(w(4, 3, 3, 3), w(4)), (w(3 * scale * scale, 4, 3, 3), w(3 * scale * scale))], [rng.random(4).astype(np.float32)], scale)


class ReadNcnnTest(unittest.TestCase):
    def test_reads_weights_back_unchanged(self):
        for scale in (1, 2):
            net = tiny(scale)
            got = convert.read_ncnn(param(net), blob(net))
            self.assertEqual(scale, got.scale)
            for (w, b), (gw, gb) in zip(net.convs, got.convs):
                np.testing.assert_array_equal(w, gw)
                np.testing.assert_array_equal(b, gb)
            np.testing.assert_array_equal(net.slopes[0], got.slopes[0])

    def test_refuses_left_over_weights_and_other_layers(self):
        net = tiny(1)
        with self.assertRaises(ValueError):
            convert.read_ncnn(param(net), blob(net) + bytes(4))
        with self.assertRaises(ValueError):
            convert.read_ncnn(param(net).replace('PReLU', 'ReLU'), blob(net))
        int8 = bytearray(blob(net))
        int8[0:4] = struct.pack('<I', 0x000D4B38)
        with self.assertRaises(ValueError):
            convert.read_ncnn(param(net), bytes(int8))


class ReferenceTest(unittest.TestCase):
    def test_convolution_is_zero_padded_cross_correlation(self):
        rng = np.random.default_rng(2)
        x = rng.random((2, 5, 4))
        w = rng.random((3, 2, 3, 3))
        b = rng.random(3)
        padded = np.pad(x, ((0, 0), (1, 1), (1, 1)))
        want = np.empty((3, 5, 4))
        for o in range(3):
            for y in range(5):
                for z in range(4):
                    want[o, y, z] = (padded[:, y:y + 3, z:z + 3] * w[o]).sum() + b[o]
        np.testing.assert_allclose(convert.conv3x3(x, w, b), want, rtol=1e-12)

    def test_pixel_shuffle_is_pytorchs_and_the_input_is_added_enlarged(self):
        net = tiny(2)
        x = np.random.default_rng(3).random((3, 4, 5))
        y = x
        for i, (w, b) in enumerate(net.convs):
            y = convert.conv3x3(y, w, b)
            if i < len(net.slopes):
                y = np.where(y >= 0, y, net.slopes[i][:, None, None] * y)
        got = convert.reference(net, x)
        for c in range(3):
            for i in range(2):
                for j in range(2):
                    np.testing.assert_allclose(got[c, i::2, j::2], y[c * 4 + i * 2 + j] + x[c], rtol=1e-12)

    def test_depth_to_space_reads_the_pixel_shuffles_channels(self):
        order = convert.depth_to_space_order(2)
        # TensorFlow's channel (i * 2 + j) * 3 + c holds output pixel (i, j) of color c: PyTorch's c * 4 + i * 2 + j.
        for i in range(2):
            for j in range(2):
                for c in range(3):
                    self.assertEqual(c * 4 + i * 2 + j, order[(i * 2 + j) * 3 + c])
        np.testing.assert_array_equal(np.arange(3), convert.depth_to_space_order(1))


if __name__ == '__main__':
    unittest.main()
