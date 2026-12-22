#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Tests for truth-check.py — PILOT.

The idea is the one of docx/selftest.py: a check that cannot fail is
worse than no check. A small, clean fixture tree must pass with no
warning. Each test then damages the tree in ONE way, and the matching
check must report its own code.

    python3 -m unittest discover -s tools -p 'test_truth_check.py'   (from thesis/)
"""
import importlib.util
import os
import re
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
import warnings

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, 'truth-check.py')


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


tc = load('truth_check', TOOL)
sync = load('sync_for_tests', os.path.join(HERE, 'sync.py'))


# ---------------------------------------------------------------- fixture

TEX = r"""
%%blk x.head
\chapter{Example}
\label{ch:x}

%%blk x.p1
Computers fail in many ways~\cite{alpha}. The campaign uses six blocks.

%%blk x.p2
The steady-state throughput of etcd is \meas{etcd.tput.n3} operations
per second.

%%blk x.fig
\dgfigure{fig:f}{Short caption.}{A longer caption.}%
{\input{figures/src/fig-f}}
"""

FIG = r"""
\begin{dgflow}
  \node at (0,0) {\fl{f.head}};
  \node at (1,0) {\fl{f.claim}};
\end{dgflow}
"""

LABELS = r"""
\providecommand{\deflabel}[2]{}
\deflabel{f.claim}{six blocks}
\deflabel{f.head}{Header}
"""

BIB = r"""
@article{alpha,
  author = {A. Author},
  title  = {Alpha},
  journal = {J},
  year   = {2000},
  verification = {[corpus 1] VERIFIED-PDF}
}
@article{beta,
  author = {B. Author},
  title  = {Beta},
  journal = {J},
  year   = {2001},
  verification = {UNVERIFIED}
}
@article{gamma,
  author = {C. Author},
  title  = {Gamma},
  journal = {J},
  year   = {2002},
  verification = {VERIFIED-DOI (Crossref). Not in corpus.}
}
@misc{delta,
  title  = {Delta page},
  verification = {GREY. VERIFIED-WEB 2026-12-13: the page says "the
                  default is to flush nothing"}
}
"""

MEAS = r"""
% ---------------------------------------------------------------------
%  RQ4 — empirical behavior, E1 steady state
% ---------------------------------------------------------------------
\pendingmeasurement{etcd.tput.n3}

% ---------------------------------------------------------------------
%  RQ9 — a group that names no experiment
% ---------------------------------------------------------------------
\pendingmeasurement{orphan.key}
"""

CORPUS_ALPHA = "Chapter 1.\nComputers are faul-\nty: they crash, and they slow down.\n"

PLAN = "D20  R = 6. A base cell runs once in each of 6 blocks.\n"

SPINE = """
[rq RQ4]
text = Empirical behavior

[exp E1]
text = Steady state
rq   = RQ4

[job x.job]
text = Chapter X explains the example.
"""


def graph(hashes):
    return textwrap.dedent("""
    [block x.p1]
    hash   = {p1}
    gist   = Machines fail; the campaign has six blocks.
    serves = x.job

    [claim x.p1#1]
    says  = Computers fail in many ways.
    cites = alpha
    ev    = supports alpha | corpus:alpha.txt | p. 1 | computers are faulty

    [claim x.p1#2]
    says  = The campaign uses six blocks.
    ev    = supports repo | repo:docs/plan.md | D20 | R = 6

    [block x.p2]
    hash   = {p2}
    gist   = The throughput of etcd is a measured value.
    serves = E1

    [block x.fig]
    hash   = {fig}
    gist   = The figure shows the six blocks.
    serves = x.job

    [claim x.fig#1]
    says   = The campaign uses six blocks.
    covers = f.claim
    ev     = supports repo | repo:docs/plan.md | D20 | 6 blocks

    [figure fig-f]
    fighash    = {fig_f}
    structural = f.head
    """).format(**hashes)


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)


def read(path):
    with open(path, encoding='utf-8') as f:
        return f.read()


class Tree:
    """A throw-away thesis tree: repo/thesis/... plus repo/corpus."""

    def __init__(self):
        self.repo = tempfile.mkdtemp(prefix='truthcheck-')
        self.root = os.path.join(self.repo, 'thesis')
        self.tex = os.path.join(self.root, 'content', 'en', 'chx.tex')
        self.graph = os.path.join(self.root, 'truth', 'chx.tg')
        self.bib = os.path.join(self.root, 'bib', 'references.bib')
        write(self.tex, TEX)
        write(os.path.join(self.root, 'figures', 'src', 'fig-f.tex'), FIG)
        write(os.path.join(self.root, 'figures', 'labels-en.tex'), LABELS)
        write(self.bib, BIB)
        write(os.path.join(self.root, 'data', 'measurements.tex'), MEAS)
        write(os.path.join(self.root, 'truth', 'spine.tg'), SPINE)
        write(os.path.join(self.repo, 'corpus', 'alpha.txt'), CORPUS_ALPHA)
        write(os.path.join(self.repo, 'docs', 'plan.md'), PLAN)
        hashes = {b[0].split('.')[-1]: sync.digest(b[2])
                  for b in sync.parse(self.tex)}
        hashes['fig_f'] = tc.figure_digest(self.root, 'fig-f')
        write(self.graph, graph(hashes))

    def run(self):
        return tc.check('chx', root=self.root, repo=self.repo)

    def restamp(self):
        """Bring every block hash up to date, as if the graph had been
        rebuilt after the text change. Isolates the damage under test."""
        text = read(self.graph)
        for bid, _h, body, _l in sync.parse(self.tex):
            text = re.sub(r'(\[block %s\]\nhash\s*=\s*)\S+' % re.escape(bid),
                          lambda m: m.group(1) + sync.digest(body), text)
        write(self.graph, text)

    def replace(self, path, old, new):
        text = read(path)
        assert old in text, 'fixture drift: %r not in %s' % (old, path)
        write(path, text.replace(old, new, 1))

    def cleanup(self):
        shutil.rmtree(self.repo, ignore_errors=True)


def warn_codes(findings):
    return sorted({f.code for f in findings if f.level == 'WARN'})


class TruthCheckTest(unittest.TestCase):

    def setUp(self):
        # The reused tools (sync.py, cite-check.py, data-check.py) read
        # files with open(...).read() and leave them to the collector.
        # That is theirs, not a defect of the code under test.
        warnings.simplefilter('ignore', ResourceWarning)
        self.t = Tree()

    def tearDown(self):
        self.t.cleanup()

    def assertOnly(self, code):
        """The damage raises its own code, and only that one."""
        got = warn_codes(self.t.run())
        self.assertEqual(got, [code], 'expected only %s, got %s' % (code, got))

    # -- the baseline ----------------------------------------------------

    def test_clean_tree_has_no_warning(self):
        self.assertEqual(warn_codes(self.t.run()), [])

    # -- paragraphs and the spine ----------------------------------------

    def test_T01_paragraph_with_no_entry(self):
        self.t.replace(self.t.graph, '[block x.p2]', '[block x.gone]')
        codes = warn_codes(self.t.run())
        self.assertIn('T01', codes)   # x.p2 has no entry now
        self.assertIn('T03', codes)   # and x.gone is an orphan

    def test_T01_paragraph_with_empty_gist(self):
        self.t.replace(self.t.graph,
                       'gist   = The throughput of etcd is a measured value.',
                       'gist   =')
        self.assertOnly('T01')

    def test_heading_needs_no_entry(self):
        # x.head has no entry in the clean graph, and that is correct.
        self.assertNotIn('x.head', read(self.t.graph))
        self.assertEqual(warn_codes(self.t.run()), [])

    def test_heading_with_a_two_line_title_needs_no_entry(self):
        self.t.replace(self.t.tex, r'\chapter{Example}',
                       '\\chapter[Example]\n{\\raggedright An \\emph{example}'
                       '\\endgraf}')
        self.assertEqual(warn_codes(self.t.run()), [])

    def test_text_directly_under_a_heading_is_checked(self):
        self.t.replace(self.t.tex, r'\label{ch:x}',
                       '\\label{ch:x}\nNew text~\\cite{gamma}.')
        self.assertEqual(warn_codes(self.t.run()), ['T01', 'T04'])

    def test_T08_paragraph_that_serves_nothing(self):
        self.t.replace(self.t.graph, 'serves = E1', 'serves =')
        self.assertOnly('T08')

    def test_T11_link_to_an_id_not_in_the_spine(self):
        self.t.replace(self.t.graph, 'serves = E1', 'serves = E9')
        codes = warn_codes(self.t.run())
        self.assertIn('T11', codes)
        self.assertIn('T08', codes)   # nothing valid is left

    # -- staleness ---------------------------------------------------------

    def test_T02_text_changed_after_the_graph_was_built(self):
        self.t.replace(self.t.tex, 'many ways', 'several ways')
        self.assertOnly('T02')

    def test_rewrapping_a_paragraph_is_not_a_change(self):
        self.t.replace(self.t.tex, 'Computers fail in many ways',
                       'Computers fail\nin many ways')
        self.assertEqual(warn_codes(self.t.run()), [])

    # -- citations, claims, evidence --------------------------------------

    def test_T04_citation_with_no_claim(self):
        self.t.replace(self.t.tex, 'six blocks.', 'six blocks~\\cite{gamma}.')
        self.t.restamp()
        self.assertOnly('T04')

    def test_T05_claim_with_no_evidence(self):
        self.t.replace(self.t.graph,
                       'ev    = supports alpha | corpus:alpha.txt | p. 1 | '
                       'computers are faulty\n', '')
        self.assertOnly('T05')

    def test_T05_cited_source_with_no_evidence_of_its_own(self):
        self.t.replace(self.t.tex, r'\cite{alpha}', r'\cite{alpha,gamma}')
        self.t.replace(self.t.graph, 'cites = alpha', 'cites = alpha gamma')
        self.t.restamp()
        self.assertOnly('T05')

    def test_T05_claim_that_its_only_evidence_contradicts(self):
        self.t.replace(self.t.graph, 'supports alpha', 'contradicts alpha')
        self.assertOnly('T05')

    def test_contradicting_evidence_is_reported_beside_support(self):
        self.t.replace(self.t.graph, 'ev    = supports alpha',
                       'ev    = contradicts alpha | corpus:alpha.txt | p. 1 | '
                       'they slow down\n        supports alpha')
        findings = self.t.run()
        self.assertEqual(warn_codes(findings), [])
        self.assertTrue(any(f.code == 'T05' and f.level == 'INFO'
                            and 'contradicts' in f.msg for f in findings))

    def test_T11_evidence_with_no_label(self):
        self.t.replace(self.t.graph, 'supports repo | repo:docs/plan.md | D20 | R = 6',
                       '| repo:docs/plan.md | D20 | R = 6')
        self.assertOnly('T11')

    def test_T05_placeholder_quote_is_no_quote(self):
        # --scaffold prints "? | ? | ?": an unfilled quote is not evidence.
        clean = read(self.t.graph)
        for quote in ('?', '...', '\u2014'):
            with self.subTest(quote=quote):
                write(self.t.graph, clean)
                self.t.replace(self.t.graph, '| computers are faulty',
                               '| ' + quote)
                self.assertOnly('T05')

    def test_T05_placeholder_locator_is_no_locator(self):
        clean = read(self.t.graph)
        for locator in ('@page', '?'):
            with self.subTest(locator=locator):
                write(self.t.graph, clean)
                self.t.replace(self.t.graph, '| p. 1 |', '| %s |' % locator)
                self.assertOnly('T05')

    def test_T07_quote_is_searched_even_with_no_locator(self):
        self.t.replace(self.t.graph, '| p. 1 | computers are faulty',
                       '| @page | computers are always faulty')
        self.assertEqual(warn_codes(self.t.run()), ['T05', 'T07'])

    def test_T06_evidence_from_an_unverified_source(self):
        self.t.replace(self.t.graph, 'cites = alpha', 'cites = alpha beta')
        self.t.replace(self.t.graph,
                       'ev    = supports alpha | corpus:alpha.txt',
                       'ev    = supports beta | note | p. 2 | anything\n'
                       '        supports alpha | corpus:alpha.txt')
        self.assertIn('T06', warn_codes(self.t.run()))

    def test_T06_evidence_from_a_metadata_only_source(self):
        # VERIFIED-DOI proves the reference exists, not what it says.
        self.t.replace(self.t.graph,
                       'ev    = supports alpha | corpus:alpha.txt',
                       'ev    = supports gamma | note | p. 2 | Crossref\n'
                       '        supports alpha | corpus:alpha.txt')
        self.assertIn('T06', warn_codes(self.t.run()))

    def test_T07_quote_not_in_the_copy(self):
        self.t.replace(self.t.graph, '| computers are faulty',
                       '| computers are always faulty')
        self.assertOnly('T07')

    def test_T07_quote_matches_across_hyphenation_and_case(self):
        # "faul-\nty" in the copy, "Computers" capitalised: still found.
        self.assertIn('faul-\nty', CORPUS_ALPHA)
        self.assertEqual(warn_codes(self.t.run()), [])

    def test_T07_quote_must_match_numbers_signs_and_whole_words(self):
        for copy, quote in (('R = 60 blocks', 'R = 6'),
                            ('R = 16 blocks', '6 blocks'),
                            ('if n < 3 then', 'n > 3'),
                            ('if n >= 3 then', 'n > 3'),
                            ('about 110ms.', '10ms'),
                            ('a rate of 15 %', 'rate of 1.5'),
                            ('a rate of 1.5 %', 'a rate of 1'),
                            ('runs 6 0 times', 'runs 60 times'),
                            ('it is unsafe', 'safe')):
            with self.subTest(copy=copy, quote=quote):
                self.assertFalse(tc.has_quote(copy, quote))

    def test_quote_matches_across_pdf_line_breaks(self):
        for copy, quote in (('the faul-\nty node', 'faulty node'),
                            ('a fault-\ntolerant system', 'fault-tolerant system'),
                            ('a fault-\ntolerant system', 'tolerant system'),
                            ('e\ufb03cient \u201cquorum\u201d', 'Efficient "quorum"'),
                            ('R = 60, then R = 6.', 'R = 6'),
                            ('if n \u2265 3', 'n >= 3'),
                            ('O(n 3 ) cost', 'O(n3) cost')):
            with self.subTest(copy=copy, quote=quote):
                self.assertTrue(tc.has_quote(copy, quote))

    def test_T07_number_in_the_copy_changed(self):
        self.t.replace(os.path.join(self.t.repo, 'docs', 'plan.md'),
                       'R = 6.', 'R = 60.')
        self.assertOnly('T07')

    def test_T07_quote_checked_in_the_bib_note(self):
        self.t.replace(self.t.graph,
                       'ev    = supports alpha | corpus:alpha.txt',
                       'ev    = supports delta | note | web page | '
                       'the default is to flush everything\n'
                       '        supports alpha | corpus:alpha.txt')
        self.assertIn('T07', warn_codes(self.t.run()))

    def test_T07_quote_checked_in_a_repo_file(self):
        self.t.replace(self.t.graph, '| D20 | R = 6', '| D20 | R = 7')
        self.assertOnly('T07')

    def test_web_copy_is_reported_not_trusted(self):
        self.t.replace(self.t.graph, 'repo:docs/plan.md | D20 | R = 6',
                       'web:https://example.org | D20 | R = 6')
        findings = self.t.run()
        self.assertEqual(warn_codes(findings), [])
        self.assertTrue(any(f.code == 'T07' and f.level == 'INFO'
                            for f in findings))

    def test_T11_evidence_from_a_key_not_in_the_bib(self):
        self.t.replace(self.t.graph, 'supports alpha | corpus',
                       'supports nosuchkey | corpus')
        self.assertIn('T11', warn_codes(self.t.run()))

    def test_T11_malformed_section_header(self):
        clean = read(self.t.graph)
        for header in ('[claim x.p1 #2]', '[claim x.p1#2', ' [claim x.p1#2]'):
            with self.subTest(header=header):
                write(self.t.graph, clean)
                self.t.replace(self.t.graph, '[claim x.p1#2]', header)
                self.assertOnly('T11')
                # and its evidence is not given to the claim above it
                c1 = [s for s in tc.parse_tg(self.t.graph)
                      if s.id == 'x.p1#1'][0]
                self.assertEqual(len(c1.fields['ev']), 1)

    def test_T11_line_that_is_no_key(self):
        self.t.replace(self.t.graph, 'serves = E1', 'serves = E1\nreview: x')
        self.assertOnly('T11')

    def test_T11_malformed_header_in_the_spine(self):
        spine = os.path.join(self.t.root, 'truth', 'spine.tg')
        self.t.replace(spine, '[rq RQ4]', '[rq RQ 4]')
        self.assertOnly('T11')

    # -- measurements ------------------------------------------------------

    def test_T09_measurement_with_no_experiment(self):
        self.t.replace(self.t.tex, r'\meas{etcd.tput.n3}', r'\meas{orphan.key}')
        self.t.restamp()
        self.assertOnly('T09')

    def test_pilot_and_testbed_values_need_no_experiment(self):
        # They set up or describe the campaign (measurements.tex, NAMING).
        path = os.path.join(self.t.root, 'data', 'measurements.tex')
        clean = read(path)
        for title in ('the pilot: r_max and window', 'the testbed: fsync time'):
            with self.subTest(title=title):
                write(path, clean)
                self.t.replace(path, 'E1 steady state', title)
                self.assertEqual(warn_codes(self.t.run()), [])

    def test_T09_measurement_not_declared(self):
        self.t.replace(self.t.tex, r'\meas{etcd.tput.n3}', r'\meas{no.such}')
        self.t.restamp()
        self.assertOnly('T09')

    # -- figures -------------------------------------------------------------

    def test_T10_figure_statement_with_no_claim(self):
        self.t.replace(self.t.graph, 'covers = f.claim\n', '')
        self.assertOnly('T10')

    def two_figures(self):
        """x.fig holds fig-f and fig-g, each with one claimed label."""
        src = os.path.join(self.t.root, 'figures', 'src')
        write(os.path.join(src, 'fig-g.tex'), '\\node {\\fl{g.claim}};\n')
        self.t.replace(self.t.tex, r'{\input{figures/src/fig-f}}',
                       '{\\input{figures/src/fig-f}\\input{figures/src/fig-g}}')
        self.t.replace(self.t.graph, 'covers = f.claim',
                       'covers = f.claim g.claim')
        with open(self.t.graph, 'a', encoding='utf-8') as f:
            f.write('\n[figure fig-g]\nfighash = %s\n'
                    % tc.figure_digest(self.t.root, 'fig-g'))
        self.t.restamp()

    def test_one_block_with_two_figures(self):
        self.two_figures()
        self.assertEqual(warn_codes(self.t.run()), [])

    def test_T11_label_that_neither_figure_uses(self):
        self.two_figures()
        self.t.replace(self.t.graph, 'g.claim', 'g.claim g.gone')
        got = [f for f in self.t.run() if f.level == 'WARN']
        self.assertEqual([f.code for f in got], ['T11'])   # once, not per figure

    def test_T11_label_of_a_figure_that_has_no_labels(self):
        write(os.path.join(self.t.root, 'figures', 'src', 'fig-f.tex'),
              '\\node {};\n')
        self.t.replace(self.t.graph, 'structural = f.head', 'structural =')
        self.assertIn('T11', warn_codes(self.t.run()))

    def test_T10_new_figure_label_with_no_claim(self):
        self.t.replace(os.path.join(self.t.root, 'figures', 'src', 'fig-f.tex'),
                       r'\end{dgflow}',
                       '  \\node at (2,0) {\\fl{f.added}};\n\\end{dgflow}')
        codes = warn_codes(self.t.run())
        self.assertIn('T10', codes)
        self.assertIn('T02', codes)   # the figure changed after the graph

    def test_a_label_that_spans_lines_is_read_whole(self):
        path = os.path.join(self.t.root, 'figures', 'labels-en.tex')
        with open(path, 'a', encoding='utf-8') as f:
            f.write('\\deflabel{f.long}{\\textbf{Load}\\\\\n  open loop}  % note\n')
        self.assertEqual(tc.labels(self.t.root)['f.long'],
                         '\\textbf{Load}\\\\\n  open loop')

    def test_T02_figure_text_changed_after_the_graph_was_built(self):
        # The paragraph text is the same, but what the figure SAYS moved.
        self.t.replace(os.path.join(self.t.root, 'figures', 'labels-en.tex'),
                       '{six blocks}', '{seven blocks}')
        self.assertOnly('T02')

    # -- the command line -----------------------------------------------------

    def cli(self, *args):
        return subprocess.run(
            [sys.executable, TOOL, 'chx', '--root', self.t.root,
             '--repo', self.t.repo] + list(args),
            capture_output=True, text=True)

    def test_cli_exit_code_follows_warnings(self):
        self.assertEqual(self.cli().returncode, 0)
        self.t.replace(self.t.graph, 'serves = E1', 'serves =')
        r = self.cli()
        self.assertEqual(r.returncode, 1)
        # cite-check's format: file:line: [CODE/LEVEL] message
        self.assertRegex(r.stdout, r'chx\.tex:\d+: \[T08/WARN\] ')

    def test_cli_outline_lists_every_gist(self):
        self.t.replace(self.t.graph,
                       'gist   = The throughput of etcd is a measured value.',
                       'gist   =')
        r = self.cli('--outline')
        self.assertIn('x.p1', r.stdout)
        self.assertIn('Machines fail; the campaign has six blocks.', r.stdout)
        self.assertRegex(r.stdout, r'x\.p2.*NO GIST')

    def test_cli_scaffold_stubs_only_new_or_stale_blocks(self):
        self.t.replace(self.t.tex, 'many ways', 'several ways')
        r = self.cli('--scaffold')
        self.assertIn('[block x.p1]', r.stdout)
        self.assertIn('hash   = ' + sync.digest(
            [b for b in sync.parse(self.t.tex) if b[0] == 'x.p1'][0][2]),
            r.stdout)
        self.assertIn('cites = alpha', r.stdout)
        self.assertNotIn('[block x.p2]', r.stdout)


if __name__ == '__main__':
    unittest.main()
