"""Checks the AI model catalog against its source: every file's size and SHA-256.

Run from the repository root with Python 3.10+ (standard library only):

    py tools/models/check_catalog.py [--cache <dir>]    # downloads every catalog file once, then checks it
    py tools/models/check_catalog.py --list             # lists the files it would check, downloading nothing
    py tools/models/check_catalog.py --hash <file>...   # size and SHA-256 of files, for new entries

Reads `ModelCatalog.kt` for the pinned base URLs and each `file("path", bytes, sha256)` (from
BASE) and `hosted("path", bytes, sha256)` (from HOSTED_BASE), and `ShaderCatalog.kt` for its
pinned BASE and each `file(...)` there (the Anime4K shaders). A hash is a literal, a string
constant, or the element of the `listOf("...").mapIndexed { n, x -> ... }` block the call sits
in, whose index fills `$n` in the path. Files are kept under --cache (default: a temporary
folder, removed afterward) by their path, so a second run downloads nothing. Exits 1 when any
file is missing or differs, or when a call cannot be read.

Tests: `py -m unittest discover tools/models` from the repository root.
"""
import argparse
import hashlib
import pathlib
import re
import shutil
import sys
import tempfile
import urllib.request

CATALOG = pathlib.Path('app/src/main/java/minty/emanata/ai/ModelCatalog.kt')
SHADERS = pathlib.Path('app/src/main/java/minty/emanata/ai/ShaderCatalog.kt')

HASH = re.compile(r'[0-9a-f]{64}')
CALL = re.compile(r'\b(file|hosted)\(\s*"([^"]+)",\s*([\d_]+),\s*("[0-9a-f]{64}"|\w+)\s*\)')
ANY_CALL = re.compile(r'(?<!fun )\b(?:file|hosted)\(')
MAPPED = re.compile(r'listOf\(((?:\s*"[0-9a-f]{64}",?)+)\s*\)\s*\.mapIndexed\s*\{\s*(\w+)\s*,\s*(\w+)\s*->')


class Unread(Exception):
    """A catalog call whose path or hash cannot be worked out."""


def sha256(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def block_end(text: str, start: int) -> int:
    """The index just past the brace closing the one at [start]."""
    depth = 0
    for i in range(start, len(text)):
        depth += {'{': 1, '}': -1}.get(text[i], 0)
        if depth == 0:
            return i + 1
    raise Unread(f'block at {start} never closes')


def calls(text: str) -> list[tuple[str, str, int, str]]:
    """Every `file(...)` and `hosted(...)` call as (kind, path, bytes, sha256); a mapped block's calls once per element."""
    constants = dict(re.findall(r'const val (\w+) = "([0-9a-f]{64})"', text))

    def read(m: re.Match, names: dict[str, str]) -> tuple[str, str, int, str]:
        kind, path, n, h = m.groups()
        for name, value in names.items():
            path = path.replace('${' + name + '}', value).replace('$' + name, value)
        h = h.strip('"') if h.startswith('"') else names.get(h, constants.get(h))
        if h is None or not HASH.fullmatch(h) or '$' in path:
            raise Unread(m.group(0))
        return kind, path, int(n.replace('_', '')), h

    found, spans = [], []
    for m in MAPPED.finditer(text):
        end = block_end(text, m.start() + m.group(0).rindex('{'))
        spans.append((m.start(), end))
        body = text[m.end():end]
        for index, element in enumerate(HASH.findall(m.group(1))):
            names = {m.group(2): str(index), m.group(3): element}
            found += [read(c, names) for c in CALL.finditer(body)]
    for c in CALL.finditer(text):
        if not any(a <= c.start() < b for a, b in spans):
            found.append(read(c, {}))
    sites, read_sites = len(ANY_CALL.findall(text)), len(CALL.findall(text))
    if sites != read_sites:
        raise Unread(f'{sites - read_sites} of {sites} calls not in the form file("path", bytes, sha256)')
    return found


def entries(text: str) -> list[tuple[str, str, int, str]]:
    """Every catalog file as (URL, cache path, bytes, sha256): `file(...)` from BASE, `hosted(...)` from HOSTED_BASE."""
    commit = re.search(r'const val COMMIT = "([0-9a-f]{40})"', text).group(1)
    base = re.search(r'const val BASE = "([^"]+)"', text).group(1).replace('$COMMIT', commit)
    repository = re.search(r'const val HOSTED_REPOSITORY = "([^"]+)"', text).group(1)
    revision = re.search(r'const val HOSTED_REVISION = "([0-9a-f]{40})"', text).group(1)
    hosted = re.search(r'const val HOSTED_BASE = "([^"]+)"', text).group(1)
    hosted = hosted.replace('$HOSTED_REPOSITORY', repository).replace('$HOSTED_REVISION', revision)
    return [((base if kind == 'file' else hosted) + p, f'{kind}/{p}', n, h) for kind, p, n, h in calls(text)]


def shader_entries(text: str) -> list[tuple[str, str, int, str]]:
    """Every shader file of `ShaderCatalog.kt` as (URL, cache path, bytes, sha256): `file(...)` from its BASE."""
    commit = re.search(r'const val COMMIT = "([0-9a-f]{40})"', text).group(1)
    base = re.search(r'const val BASE = "([^"]+)"', text).group(1).replace('$COMMIT', commit)
    return [(base + p, f'shader/{p}', n, h) for _, p, n, h in calls(text)]


def all_entries() -> list[tuple[str, str, int, str]]:
    return entries(CATALOG.read_text(encoding='utf-8')) + shader_entries(SHADERS.read_text(encoding='utf-8'))


def check(cache: pathlib.Path) -> int:
    files = all_entries()
    bad = 0
    for url, path, size, digest in files:
        local = cache / path
        if not local.is_file():
            local.parent.mkdir(parents=True, exist_ok=True)
            try:
                with urllib.request.urlopen(url, timeout=60) as r, local.open('wb') as out:
                    shutil.copyfileobj(r, out)
            except OSError as e:
                print(f'MISSING {path}: {e}')
                local.unlink(missing_ok=True)
                bad += 1
                continue
        got_size, got = local.stat().st_size, sha256(local)
        if got_size != size or got != digest:
            print(f'DIFFERS {path}: {got_size} bytes, {got}')
            bad += 1
        else:
            print(f'ok      {path}')
    print(f'{len(files) - bad} of {len(files)} files match')
    return 1 if bad else 0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--cache', type=pathlib.Path, help='keep downloads here')
    ap.add_argument('--list', action='store_true', help='list the files to check, downloading nothing')
    ap.add_argument('--hash', nargs='+', type=pathlib.Path, help='print size and SHA-256 of these files')
    a = ap.parse_args()
    if a.hash:
        for p in a.hash:
            print(f'{p.stat().st_size}\t{sha256(p)}\t{p}')
        return 0
    try:
        if a.list:
            for url, _, size, digest in all_entries():
                print(f'{size}\t{digest}\t{url}')
            return 0
        if a.cache:
            return check(a.cache)
        with tempfile.TemporaryDirectory() as tmp:
            return check(pathlib.Path(tmp))
    except Unread as e:
        print(f'UNREAD  {e}')
        return 1


if __name__ == '__main__':
    sys.exit(main())
