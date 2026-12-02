"""Tests for check_catalog.py's reading of the catalogs: `py -m unittest discover tools/models` from the repository root."""
import pathlib
import unittest

import check_catalog

ROOT = pathlib.Path(__file__).resolve().parents[2]
A, B, C = 'a' * 64, 'b' * 64, 'c' * 64


class CallsTest(unittest.TestCase):
    def test_literal_and_constant_hashes(self):
        text = f'''
            private const val SHARED = "{C}"
            val x = model(file("dir/one.param", 1_024, "{A}"), hosted("dir/one.bin", 2, SHARED))
        '''
        self.assertEqual([('file', 'dir/one.param', 1024, A), ('hosted', 'dir/one.bin', 2, C)], check_catalog.calls(text))

    def test_a_mapped_block_runs_once_per_element(self):
        text = f'''
            private const val PARAM = "{C}"
            val levels = listOf(
                "{A}",
                "{B}"
            ).mapIndexed {{ n, bin ->
                vgg(
                    n,
                    hosted("set/level$n.param", 703, PARAM),
                    hosted("set/level${{n}}.bin", 9, bin)
                )
            }}
            val after = file("other.bin", 5, "{A}")
        '''
        self.assertEqual([
            ('hosted', 'set/level0.param', 703, C), ('hosted', 'set/level0.bin', 9, A),
            ('hosted', 'set/level1.param', 703, C), ('hosted', 'set/level1.bin', 9, B),
            ('file', 'other.bin', 5, A),
        ], check_catalog.calls(text))

    def test_an_unknown_name_or_path_variable_is_unread(self):
        for text in (
            'val x = hosted("a.bin", 1, NOT_A_CONSTANT)',
            f'val x = hosted("a$level.bin", 1, "{A}")',
            f'val x = hosted("a.bin", 1, "{A}".lowercase())',
            'val x = file(path, 1, hash)',
        ):
            with self.subTest(text), self.assertRaises(check_catalog.Unread):
                check_catalog.calls(text)

    def test_the_definitions_are_not_calls(self):
        text = 'private fun file(path: String, bytes: Long, sha256: String) = ModelFile(path, BASE + path, bytes, sha256)'
        self.assertEqual([], check_catalog.calls(text))


class CatalogTest(unittest.TestCase):
    def test_every_waifu2x_art_file_is_checked_at_the_hosted_revision(self):
        text = (ROOT / check_catalog.CATALOG).read_text(encoding='utf-8')
        files = check_catalog.entries(text)
        vgg7 = [(url, size) for url, _, size, _ in files if '/waifu2x-vgg7-art/' in url]
        names = [url.rsplit('/', 1)[1] for url, _ in vgg7]
        self.assertEqual(sorted(f'waifu2x-vgg7-art-noise{n}.{ext}' for n in range(4) for ext in ('param', 'bin')), sorted(names))
        revision = check_catalog.re.search(r'const val HOSTED_REVISION = "([0-9a-f]{40})"', text).group(1)
        self.assertTrue(all(f'/resolve/{revision}/' in url for url, _ in vgg7))
        self.assertEqual(4, len({h for url, _, _, h in files if url.endswith('.bin') and '/waifu2x-vgg7-art/' in url}))
        self.assertEqual(len(files), len({url for url, _, _, _ in files}), 'each file once')

    def test_both_catalogs_read(self):
        shaders = check_catalog.shader_entries((ROOT / check_catalog.SHADERS).read_text(encoding='utf-8'))
        self.assertTrue(shaders and all(url.endswith('.glsl') for url, _, _, _ in shaders))


if __name__ == '__main__':
    unittest.main()
