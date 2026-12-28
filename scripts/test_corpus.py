#!/usr/bin/env python3
"""python3 scripts/test_corpus.py : corpus.py in a clone that has the list but not the papers."""
import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import corpus as C  # noqa: E402

BIB = "@article{a2001,\n  title = {A},\n  verification = {VERIFIED-PDF},\n  note = {arXiv:1234.56789}\n}\n"


class NoPapers(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        C.ROOT = C.CORPUS = Path(self.tmp.name)
        C.MANIFEST, C.BIB = C.CORPUS / "MANIFEST.tsv", C.CORPUS / "references.bib"
        C.BIB.write_text(BIB, encoding="utf-8")
        C.write_manifest([["a.pdf", "0" * 16, "3", "arXiv:1234.56789", "A", "a2001"]])

    def run_quiet(self, command, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = command(*args)
        return code, out.getvalue()

    def test_verify_counts_the_missing_papers_and_passes(self):
        code, out = self.run_quiet(C.cmd_verify)
        self.assertEqual(code, 0, out)
        self.assertIn("WARN  1 of 1 papers are not on this disk", out)

    def test_verify_still_fails_on_a_changed_paper(self):
        (C.CORPUS / "a.pdf").write_bytes(b"other")
        self.assertEqual(self.run_quiet(C.cmd_verify)[0], 1)

    def test_manifest_keeps_the_row_of_a_paper_that_is_not_here(self):
        self.run_quiet(C.cmd_manifest)
        self.assertEqual([r[5] for r in C.read_manifest()], ["a2001"])

    def test_fetch_offers_a_paper_that_is_not_here(self):
        self.assertIn("would fetch  1234.56789.pdf", self.run_quiet(C.cmd_fetch, True)[1])


if __name__ == "__main__":
    unittest.main()
