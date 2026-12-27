#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Tests for quote-check.py.

A source is a small text file with a .pdf name; the PDF reader is replaced
by a plain file read, so that no real paper is needed.

    python3 tools/test_quote_check.py   (from thesis/)
"""
import contextlib
import importlib.util
import io
import os
import shutil
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location(
    'quote_check', os.path.join(HERE, 'quote-check.py'))
qc = importlib.util.module_from_spec(spec)
spec.loader.exec_module(qc)


def _read(path):
    with open(path, encoding='utf-8') as f:
        return f.read()


qc.read_source = _read

# Longer than the "almost no text" limit, and shares nothing with the tests.
FILLER = ' '.join('filler%d' % i for i in range(150))
# seven and more words that the thesis "copies"
SENT = 'the green turtle swims slowly across the quiet northern bay'


class Base(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir)
        self.corpus = os.path.join(self.dir, 'corpus')
        os.mkdir(self.corpus)
        self.allow = os.path.join(self.dir, 'allow.tsv')

    def source(self, text, name='alpha.pdf'):
        with open(os.path.join(self.corpus, name), 'w', encoding='utf-8') as f:
            f.write(FILLER + '\n' + text + '\n' + FILLER + '\n')

    def run_on(self, body, allow=None, extra=()):
        tex = os.path.join(self.dir, 'ch.tex')
        with open(tex, 'w', encoding='utf-8') as f:
            f.write('%%blk x.p1\n' + body + '\n')
        if allow is not None:
            with open(self.allow, 'w', encoding='utf-8') as f:
                f.write(allow)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = qc.main([tex, '--corpus', self.corpus,
                            '--allow', self.allow] + list(extra))
        return code, out.getvalue()


class Quote(Base):
    def test_copied_and_unquoted(self):
        self.source(SENT)
        code, out = self.run_on('We note that\n' + SENT + '~\\cite{a}.')
        self.assertEqual(code, 1, out)
        self.assertIn('ch.tex:3: [Q01/WARN] x.p1', out)
        self.assertIn(SENT, out)
        self.assertIn('alpha.pdf', out)
        self.assertEqual(out.count('[Q01/'), 1, out)

    def test_copied_quoted_and_cited(self):
        self.source(SENT)
        for body in ("A says that ``%s''~\\cite{a}." % SENT,
                     'A says that \\enquote{%s} \\cite[p.~3]{a}.' % SENT,
                     "A \\cite{a} writes:\n\\begin{quote}\n%s\n\\end{quote}" % SENT):
            code, out = self.run_on(body)
            self.assertEqual(code, 0, body + '\n' + out)

    def test_quoted_without_citation(self):
        self.source(SENT)
        code, out = self.run_on("A says that ``%s''. B is cited here~\\cite{b}."
                                % SENT)
        self.assertEqual(code, 1, out)
        self.assertIn('[Q02/WARN]', out)
        self.assertNotIn('[Q01/', out)

    def test_abbreviation_does_not_end_the_sentence(self):
        self.source(SENT)
        code, out = self.run_on("As Smith et al.\\ \\cite{a} Say, ``%s''." % SENT)
        self.assertEqual(code, 0, out)

    def test_one_quoted_word_does_not_hide_a_copy(self):
        self.source(SENT)
        code, out = self.run_on(SENT.replace('slowly', "``slowly''") + '.')
        self.assertEqual(code, 1, out)
        self.assertIn('[Q01/WARN]', out)

    def test_six_words_pass_seven_fail(self):
        self.source(SENT)
        words = SENT.split()
        code, out = self.run_on('Here ' + ' '.join(words[:6]) + ' today.')
        self.assertEqual(code, 0, out)
        code, out = self.run_on('Here ' + ' '.join(words[:7]) + ' today.')
        self.assertEqual(code, 1, out)
        code, out = self.run_on('Here ' + ' '.join(words[:7]) + ' today.',
                                extra=['--min', '8'])
        self.assertEqual(code, 0, out)

    def test_broken_over_lines_and_by_commands(self):
        self.source(SENT)
        code, out = self.run_on(
            'The \\emph{green} turtle~\\cite{a} swims\nslowly % not text\n'
            'across the \\textbf{quiet northern}\nbay\\label{x}.')
        self.assertEqual(code, 1, out)
        self.assertIn(SENT, out)

    def test_source_hyphenation_and_ligatures(self):
        self.source('The e\ufb03cient tur-\ntle swims slowly across the state-\n'
                    'machine bay')
        code, out = self.run_on('The efficient turtle swims slowly across the '
                                'state-machine bay.')
        self.assertEqual(code, 1, out)
        self.assertIn('the efficient turtle', out)

    def test_two_sources_are_one_finding(self):
        self.source(SENT, 'alpha.pdf')
        self.source('yes ' + ' '.join(SENT.split()[:8]), 'beta.pdf')
        code, out = self.run_on(SENT + '.')
        self.assertEqual(code, 1, out)
        self.assertEqual(out.count('[Q01/'), 1, out)
        self.assertIn(SENT, out)
        self.assertIn('alpha.pdf', out)

    def test_math_tables_and_figures_are_skipped_captions_are_not(self):
        self.source(SENT)
        code, out = self.run_on(
            '\\begin{tabular}{ll}\n%s\\\\\n\\end{tabular}' % SENT)
        self.assertEqual(code, 0, out)
        code, out = self.run_on(
            '\\begin{tikzpicture}\\node{%s};\\end{tikzpicture}' % SENT)
        self.assertEqual(code, 0, out)
        for body in ('\\caption{%s}' % SENT,
                     'Text\\footnote{%s}.' % SENT,
                     '\\dgfigure{fig:x}{Short.}{%s}%%\n{\\input{figures/src/x}}'
                     % SENT):
            code, out = self.run_on(body)
            self.assertEqual(code, 1, body + '\n' + out)


class AllowList(Base):
    def test_with_a_reason(self):
        self.source(SENT)
        code, out = self.run_on(SENT + '.',
                                allow=SENT + '\ttitle of a talk\n')
        self.assertEqual(code, 0, out)

    def test_without_a_reason(self):
        self.source(SENT)
        code, out = self.run_on(SENT + '.', allow=SENT + '\n')
        self.assertEqual(code, 1, out)
        self.assertIn('[Q03/WARN]', out)
        self.assertIn('[Q01/WARN]', out)

    def test_unused(self):
        self.source(SENT)
        code, out = self.run_on('Nothing copied here.',
                                allow='# comment\n\nold phrase\ta term\n')
        self.assertEqual(code, 1, out)
        self.assertIn('[Q03/WARN]', out)

    def test_a_short_term_does_not_hide_a_longer_copy(self):
        self.source(SENT)
        code, out = self.run_on(SENT + '.', allow='green turtle\ta term\n')
        self.assertEqual(code, 1, out)
        self.assertIn('[Q01/WARN]', out)


class Corpus(Base):
    def test_no_pdfs(self):
        code, out = self.run_on(SENT + '.')
        self.assertEqual(code, 0, out)
        self.assertIn('NOT CHECKED: no source PDFs in ' + self.corpus, out)

    def test_pdf_with_almost_no_text_is_named(self):
        self.source(SENT)
        with open(os.path.join(self.corpus, 'scan.pdf'), 'w') as f:
            f.write('\f\f')
        code, out = self.run_on('Nothing copied here.')
        self.assertEqual(code, 0, out)
        self.assertIn('scan.pdf', out)

    def test_pdf_that_cannot_be_read_fails(self):
        self.source(SENT)
        qc.read_source = lambda path: None
        self.addCleanup(setattr, qc, 'read_source', _read)
        code, out = self.run_on('Nothing copied here.')
        self.assertEqual(code, 1, out)
        self.assertIn('[Q00/WARN]', out)


if __name__ == '__main__':
    unittest.main()
