"""A throwaway OPDS 1.2 catalog of a folder of comics, to check the app's online catalogs against by hand or by script.

Run with Python 3.10+ (standard library only):

    py tools/test-catalog/opds_server.py --folder <dir>          # http://127.0.0.1:4453/opds
    adb reverse tcp:4453 tcp:4453                                # the device reaches it at the same address

Each subfolder is a series, its CBZ and PDF files the books, by name. The first feed holds "Latest" (the newest
books of any series) and "Series" (their folders); books can be searched by title. A series is listed --page-size
books at a time. CBZ books are offered as files and page by page (OPDS-PSE), PDF books as files.

    --user, --password   ask for them (HTTP Basic)
    --whole              send files whole, without HTTP Range, as some servers do
    --slow-next SECONDS  wait before each list page after the first
    --hidden FILE        book names, one a line, left out of Latest; read anew each time
    --log FILE           one JSON line a request: time, method, path, query, range, sign-in, status, bytes

/page is a plain web page, which is no catalog. Nothing is written but the log. It listens on 127.0.0.1 only unless
--host says otherwise; do not open it to a network you do not trust.
"""
from __future__ import annotations

import argparse
import base64
import hmac
import json
import re
import threading
import time
import zipfile
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, unquote, urlsplit
from xml.sax.saxutils import escape, quoteattr

ATOM = "application/atom+xml;profile=opds-catalog;kind="
KINDS = {".cbz": "application/vnd.comicbook+zip", ".pdf": "application/pdf"}
IMAGES = {".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png", ".webp": "image/webp"}
CHUNK = 64 * 1024


class Shelf:
    """The books below [folder]: read anew for each request, so files may be added and removed while it runs."""

    def __init__(self, folder: Path):
        self.folder = folder.resolve()

    def series(self) -> list[str]:
        return sorted(d.name for d in self.folder.iterdir() if d.is_dir() and self.books(d.name))

    def books(self, series: str) -> list[Path]:
        folder = self.folder / series
        return sorted(f for f in folder.iterdir() if f.suffix.lower() in KINDS) if folder.is_dir() else []

    def all(self) -> list[Path]:
        return [b for s in self.series() for b in self.books(s)]

    def find(self, series: str, name: str) -> Path | None:
        """The book called [name], by comparing names: a path from a request is never opened."""
        if series not in self.series():
            return None
        return next((b for b in self.books(series) if b.name == name), None)


def pages(book: Path) -> list[str]:
    """The names of a CBZ's pages, in order; none for other kinds."""
    if book.suffix.lower() != ".cbz":
        return []
    with zipfile.ZipFile(book) as z:
        return sorted(n for n in z.namelist() if Path(n).suffix.lower() in IMAGES)


def place_of(book: Path) -> str:
    return f"{quote(book.parent.name, safe='')}/{quote(book.name, safe='')}"


def stamp(seconds: float) -> str:
    return datetime.fromtimestamp(seconds, timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def link(rel: str, kind: str, href: str, more: str = "") -> str:
    return f"<link rel={quoteattr(rel)} type={quoteattr(kind)} href={quoteattr(href)}{more}/>"


def book_entry(book: Path) -> str:
    at, count, stat = place_of(book), len(pages(book)), book.stat()
    links = [link("http://opds-spec.org/acquisition", KINDS[book.suffix.lower()], f"/file/{at}", f' length="{stat.st_size}"')]
    if count:
        links.append(link("http://vaemendis.net/opds-pse/stream", "image/jpeg", f"/leaf/{at}?n={{pageNumber}}", f' pse:count="{count}"'))
        links.append(link("http://opds-spec.org/image", "image/jpeg", f"/leaf/{at}?n=0"))
    return f"<entry><title>{escape(book.stem)}</title><id>urn:book:{escape(at)}</id><updated>{stamp(stat.st_mtime)}</updated>{''.join(links)}</entry>"


def place_entry(title: str, href: str, rel: str = "subsection") -> str:
    return (f"<entry><title>{escape(title)}</title><id>urn:place:{escape(href)}</id><updated>2026-01-01T00:00:00Z</updated>"
            f"<content type=\"text\">Browse</content>{link(rel, ATOM + 'acquisition', href)}</entry>")


def feed(title: str, entries: list[str], links: list[str] = [], total: int | None = None) -> bytes:
    found = f"<opensearch:totalResults>{total}</opensearch:totalResults>" if total is not None else ""
    top = [link("start", ATOM + "navigation", "/opds"), link("search", "application/opensearchdescription+xml", "/search.xml"), *links]
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n<feed xmlns="http://www.w3.org/2005/Atom" xmlns:pse="http://vaemendis.net/opds-pse/ns"'
        ' xmlns:opensearch="http://a9.com/-/spec/opensearch/1.1/">'
        f"<id>urn:feed:{escape(title)}</id><title>{escape(title)}</title><updated>2026-01-01T00:00:00Z</updated>"
        f"<author><name>Test catalog</name></author>{''.join(top)}{found}{''.join(entries)}</feed>"
    ).encode()


SEARCH = (
    '<?xml version="1.0" encoding="UTF-8"?>\n<OpenSearchDescription xmlns="http://a9.com/-/spec/opensearch/1.1/"><ShortName>Test</ShortName>'
    f'<Url type="{ATOM}acquisition" template="/find?q={{searchTerms}}"/></OpenSearchDescription>'
).encode()


def part(header: str | None, size: int) -> tuple[int, int] | None:
    """First and last byte of a "bytes=a-b" [header], b included; None without one, or for one not understood."""
    m = re.fullmatch(r"bytes=(\d*)-(\d*)", (header or "").strip())
    if not m or not (m[1] or m[2]):
        return None
    if not m[1]:
        return max(0, size - int(m[2])), size - 1
    return int(m[1]), min(int(m[2]) if m[2] else size - 1, size - 1)


class Catalog(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    options: argparse.Namespace
    shelf: Shelf
    writing = threading.Lock()

    def do_GET(self) -> None:
        self.answer()

    def do_HEAD(self) -> None:
        self.answer()

    def answer(self) -> None:
        url = urlsplit(self.path)
        self.query = parse_qs(url.query)
        self.sent = self.status = 0
        self.signed = self.sign_in()
        try:
            if self.signed in ("missing", "wrong"):
                self.send(401, b"sign in", "text/plain", {"WWW-Authenticate": 'Basic realm="catalog"'})
            else:
                self.route([unquote(p) for p in url.path.strip("/").split("/")])
        except (BrokenPipeError, ConnectionError):
            self.close_connection = True
        finally:
            self.note(url.path)

    def sign_in(self) -> str:
        if not self.options.user:
            return "none"
        kind, _, given = (self.headers.get("Authorization") or "").partition(" ")
        if kind.lower() != "basic":
            return "missing"
        right = base64.b64encode(f"{self.options.user}:{self.options.password}".encode())
        return "ok" if hmac.compare_digest(given.strip().encode(), right) else "wrong"

    def route(self, at: list[str]) -> None:
        if at == ["opds"]:
            self.feed("Test catalog", [place_entry("Latest", "/latest", "http://opds-spec.org/sort/new"), place_entry("Series", "/series")])
        elif at == ["latest"]:
            hidden = self.hidden()
            newest = sorted((b for b in self.shelf.all() if b.name not in hidden), key=lambda b: (-b.stat().st_mtime, b.name))
            self.feed("Latest", [book_entry(b) for b in newest[:self.options.latest]])
        elif at == ["series"]:
            self.feed("Series", [place_entry(s, f"/series/{quote(s, safe='')}") for s in self.shelf.series()])
        elif len(at) == 2 and at[0] == "series" and at[1] in self.shelf.series():
            self.one_series(at[1])
        elif at == ["find"]:
            text = self.query.get("q", [""])[0].lower()
            found = [b for b in self.shelf.all() if text in b.stem.lower()]
            self.feed("Search", [book_entry(b) for b in found], total=len(found))
        elif at == ["search.xml"]:
            self.send(200, SEARCH, "application/opensearchdescription+xml")
        elif at == ["page"]:
            self.send(200, b"<!doctype html><html><head><title>A web page</title></head><body>No catalog here.</body></html>", "text/html")
        elif len(at) == 3 and at[0] in ("file", "leaf") and (book := self.shelf.find(at[1], at[2])):
            self.file(book) if at[0] == "file" else self.leaf(book)
        else:
            self.send(404, b"not here", "text/plain")

    def one_series(self, name: str) -> None:
        size, page = self.options.page_size, max(1, self.number("page", 1))
        if page > 1:
            time.sleep(self.options.slow_next)
        books = self.shelf.books(name)
        on = [link("next", ATOM + "acquisition", f"/series/{quote(name, safe='')}?page={page + 1}")] if page * size < len(books) else []
        self.feed(name, [book_entry(b) for b in books[(page - 1) * size:page * size]], on, len(books))

    def leaf(self, book: Path) -> None:
        names, n = pages(book), self.number("n", 0)
        if not 0 <= n < len(names):
            return self.send(404, b"no such page", "text/plain")
        with zipfile.ZipFile(book) as z:
            self.send(200, z.read(names[n]), IMAGES[Path(names[n]).suffix.lower()])

    def file(self, book: Path) -> None:
        size, kind = book.stat().st_size, KINDS[book.suffix.lower()]
        asked = None if self.options.whole else part(self.headers.get("Range"), size)
        if asked and asked[0] > asked[1]:
            return self.send(416, b"", kind, {"Content-Range": f"bytes */{size}"})
        first, last = asked or (0, size - 1)
        more = {} if self.options.whole else {"Accept-Ranges": "bytes"}
        if asked:
            more["Content-Range"] = f"bytes {first}-{last}/{size}"
        self.head(206 if asked else 200, last - first + 1, kind, more)
        if self.command == "HEAD":
            return
        with book.open("rb") as f:
            f.seek(first)
            left = last - first + 1
            while left > 0 and (piece := f.read(min(CHUNK, left))):
                self.wfile.write(piece)
                left -= len(piece)
                self.sent += len(piece)

    def feed(self, title: str, entries: list[str], links: list[str] = [], total: int | None = None) -> None:
        self.send(200, feed(title, entries, links, total), ATOM + "acquisition")

    def send(self, status: int, body: bytes, kind: str, more: dict[str, str] = {}) -> None:
        self.head(status, len(body), kind, more)
        if self.command != "HEAD":
            self.wfile.write(body)
            self.sent += len(body)

    def head(self, status: int, length: int, kind: str, more: dict[str, str]) -> None:
        self.status = status
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(length))
        for name, value in more.items():
            self.send_header(name, value)
        self.end_headers()

    def number(self, name: str, default: int) -> int:
        text = self.query.get(name, [""])[0]
        return int(text) if text.isdecimal() else default

    def hidden(self) -> set[str]:
        file = self.options.hidden
        return set(Path(file).read_text(encoding="utf-8").splitlines()) if file and Path(file).exists() else set()

    def note(self, path: str) -> None:
        if not self.options.log:
            return
        line = json.dumps(dict(
            t=round(time.time(), 3), method=self.command, path=unquote(path), query=self.query, range=self.headers.get("Range"),
            signIn=self.signed, status=self.status, bytes=self.sent
        ))
        with self.writing, open(self.options.log, "a", encoding="utf-8") as f:
            f.write(line + "\n")

    def log_message(self, *args) -> None:
        pass


def parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--folder", required=True)
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=4453)
    p.add_argument("--user", default="")
    p.add_argument("--password", default="")
    p.add_argument("--page-size", type=int, default=20)
    p.add_argument("--latest", type=int, default=5, help="books in Latest")
    p.add_argument("--slow-next", type=float, default=0, metavar="SECONDS")
    p.add_argument("--whole", action="store_true")
    p.add_argument("--hidden", metavar="FILE")
    p.add_argument("--log", metavar="FILE")
    return p


def server(options: argparse.Namespace) -> ThreadingHTTPServer:
    if options.page_size < 1:
        raise SystemExit("--page-size: 1 or more")
    folder = Path(options.folder)
    if not folder.is_dir():
        raise SystemExit(f"no folder {folder}")
    handler = type("Handler", (Catalog,), dict(options=options, shelf=Shelf(folder)))
    return ThreadingHTTPServer((options.host, options.port), handler)


def main() -> None:
    options = parser().parse_args()
    with server(options) as s:
        print(f"http://{options.host}:{s.server_port}/opds", flush=True)
        try:
            s.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
