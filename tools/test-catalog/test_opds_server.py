"""Tests for opds_server.py: `py -m unittest discover tools/test-catalog` from the repository root."""
import base64
import json
import os
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

import opds_server as o

A = "{http://www.w3.org/2005/Atom}"
PSE = "{http://vaemendis.net/opds-pse/ns}count"


class Served(unittest.TestCase):
    def serve(self, *more: str) -> None:
        options = o.parser().parse_args(["--folder", str(self.books), "--port", "0", "--log", str(self.log), *more])
        s = o.server(options)
        threading.Thread(target=s.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True).start()
        self.addCleanup(s.server_close)
        self.addCleanup(s.shutdown)
        self.at = f"http://127.0.0.1:{s.server_port}"

    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.books = Path(tmp.name) / "books"
        self.log = Path(tmp.name) / "log.jsonl"
        for n in range(1, 6):
            self.book(f"Made up & odd/Book {n}.cbz", n)
        (self.books / "Papers").mkdir()
        (self.books / "Papers/Paper 1.pdf").write_bytes(b"%PDF-" + bytes(range(100)))
        os.utime(self.books / "Papers/Paper 1.pdf", (50, 50))
        (self.books / "Empty").mkdir()

    def book(self, name: str, age: int) -> None:
        file = self.books / name
        file.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(file, "w") as z:
            z.writestr("002.jpg", b"second")
            z.writestr("001.png", b"first")
            z.writestr("ComicInfo.xml", b"<ComicInfo/>")
        os.utime(file, (1000 * age, 1000 * age))

    def get(self, path: str, **headers: str):
        return urllib.request.urlopen(urllib.request.Request(self.at + path, headers=headers), timeout=10)

    def feed(self, path: str) -> ET.Element:
        return ET.fromstring(self.get(path).read())

    def titles(self, feed: ET.Element) -> list[str]:
        return [e.findtext(A + "title") for e in feed.iter(A + "entry")]

    def links(self, node: ET.Element, rel: str) -> list[ET.Element]:
        return [l for l in node.findall(A + "link") if l.get("rel") == rel]

    def status(self, path: str, **headers: str) -> int:
        try:
            return self.get(path, **headers).status
        except urllib.error.HTTPError as e:
            e.close()
            return e.code

    def logged(self, count: int) -> str:
        """The log once it holds [count] requests: each is noted after its answer went out."""
        end = time.time() + 5
        while (text := self.log.read_text(encoding="utf-8")).count("\n") < count and time.time() < end:
            time.sleep(0.01)
        return text


class Lists(Served):
    def test_the_first_feed_leads_to_every_series_with_books(self):
        self.serve()
        self.assertEqual(["Latest", "Series"], self.titles(self.feed("/opds")))
        series = self.feed("/series")
        self.assertEqual(["Made up & odd", "Papers"], self.titles(series))
        first = next(series.iter(A + "entry"))
        self.assertEqual([f"Book {n}" for n in range(1, 6)], self.titles(self.feed(self.links(first, "subsection")[0].get("href"))))

    def test_a_series_goes_on_page_by_page(self):
        self.serve("--page-size", "2")
        found, at = [], "/series/Made%20up%20%26%20odd"
        while at:
            feed = self.feed(at)
            found.append(self.titles(feed))
            at = next((l.get("href") for l in self.links(feed, "next")), None)
        self.assertEqual([["Book 1", "Book 2"], ["Book 3", "Book 4"], ["Book 5"]], found)

    def test_latest_is_the_newest_less_the_hidden(self):
        hidden = self.books.parent / "hidden.txt"
        self.serve("--latest", "2", "--hidden", str(hidden))
        self.assertEqual(["Book 5", "Book 4"], self.titles(self.feed("/latest")))
        hidden.write_text("Book 5.cbz\n", encoding="utf-8")
        self.assertEqual(["Book 4", "Book 3"], self.titles(self.feed("/latest")))

    def test_search_is_described_and_finds_by_title(self):
        self.serve()
        about = self.links(self.feed("/opds"), "search")[0].get("href")
        template = ET.fromstring(self.get(about).read())[1].get("template")
        self.assertEqual(["Paper 1"], self.titles(self.feed(template.replace("{searchTerms}", "PAPER"))))


class Books(Served):
    def entry(self, title: str) -> ET.Element:
        return next(self.feed("/find?q=" + title.replace(" ", "%20")).iter(A + "entry"))

    def test_a_cbz_is_streamed_in_page_order(self):
        self.serve()
        stream = self.links(self.entry("Book 1"), "http://vaemendis.net/opds-pse/stream")[0]
        self.assertEqual("2", stream.get(PSE))
        answers = [self.get(stream.get("href").replace("{pageNumber}", str(n))) for n in (0, 1)]
        self.assertEqual([("image/png", b"first"), ("image/jpeg", b"second")], [(a.headers["Content-Type"], a.read()) for a in answers])
        self.assertEqual(404, self.status(stream.get("href").replace("{pageNumber}", "2")))

    def test_a_pdf_is_a_file_only(self):
        self.serve()
        entry = self.entry("Paper 1")
        self.assertEqual([], self.links(entry, "http://vaemendis.net/opds-pse/stream"))
        file = self.links(entry, "http://opds-spec.org/acquisition")[0]
        self.assertEqual(("application/pdf", "105"), (file.get("type"), file.get("length")))

    def test_parts_of_a_file(self):
        self.serve()
        whole = (self.books / "Papers/Paper 1.pdf").read_bytes()
        for asked, given in (("bytes=5-9", whole[5:10]), ("bytes=100-", whole[100:]), ("bytes=-4", whole[-4:]), ("bytes=100-900", whole[100:])):
            answer = self.get("/file/Papers/Paper%201.pdf", Range=asked)
            self.assertEqual((206, given), (answer.status, answer.read()), asked)
        self.assertEqual(416, self.status("/file/Papers/Paper%201.pdf", Range="bytes=105-"))

    def test_whole_knows_no_parts(self):
        self.serve("--whole")
        answer = self.get("/file/Papers/Paper%201.pdf", Range="bytes=5-9")
        self.assertEqual((200, None, 105), (answer.status, answer.headers["Accept-Ranges"], len(answer.read())))

    def test_only_books_are_served(self):
        self.serve()
        outside = self.books.parent / "secret.cbz"
        outside.write_bytes(b"x")
        for path in ("/file/..%2F/secret.cbz", "/file/..", "/file/Papers/..%2F..%2Fsecret.cbz", "/file/Empty/x", "/nothing"):
            self.assertEqual(404, self.status(path), path)


class Access(Served):
    def basic(self, text: str) -> str:
        return "Basic " + base64.b64encode(text.encode()).decode()

    def test_the_password_is_asked_for_and_never_logged(self):
        self.serve("--user", "reader", "--password", "made-up")
        self.assertEqual(401, self.status("/opds"))
        self.assertEqual(401, self.status("/opds", Authorization=self.basic("reader:wrong")))
        self.assertEqual(200, self.status("/opds", Authorization=self.basic("reader:made-up")))
        log = self.logged(3)
        self.assertEqual([("missing", 401), ("wrong", 401), ("ok", 200)], [(r["signIn"], r["status"]) for r in map(json.loads, log.splitlines())])
        self.assertNotIn("made-up", log)
        self.assertNotIn(self.basic("reader:made-up").split()[1], log)


if __name__ == "__main__":
    unittest.main()
