#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""truth-check — PILOT. Checks a chapter against its claim graph.

Every paragraph block (%%blk) of an English chapter gets an entry in a
plain-text graph file, thesis/truth/<chapter>.tg: a one-line gist, and the
spine elements it serves (a research question, an experiment, a chapter
job from thesis/truth/spine.tg). Every cited statement becomes a claim
with evidence: the source, the copy that was read, the page and a short
quote. This tool checks that the graph is complete, current and honest.
It does not judge whether a quote supports a sentence: that is the
reviewer's job.

  T01  a paragraph or float with no entry, or with an empty gist
  T02  STALE: the text (or the figure) changed after the entry was made
  T03  an entry for a block that the chapter no longer has
  T04  a \\cite in a block, and no claim of that block cites the key
  T05  a claim with no evidence that supports it, a cited key with no
       evidence, or evidence with no locator or quote ("?" and "@page"
       count as none); evidence that contradicts a claim: INFO
  T06  evidence from a source whose bib note does not record that the
       content was read (UNVERIFIED, or only VERIFIED-DOI/IDX)
  T07  the quote is not in the copy named (a web copy: INFO, unchecked)
  T08  a block that serves no spine element
  T09  a \\meas key that is not declared, or whose group in
       data/measurements.tex names no experiment, pilot or testbed
  T10  a figure label (\\fl key) that no claim covers
  T11  a broken reference: unknown spine id, bib key, copy or label; a
       line of a graph file that cannot be read, such as a bad header

    python3 tools/truth-check.py ch1               the check
    python3 tools/truth-check.py ch1 --outline     reverse outline (gists)
    python3 tools/truth-check.py ch1 --scaffold    stubs for new/stale blocks

Output: "file:line: [CODE/LEVEL] message", as cite-check.py. Exit code 1
if a WARN is found. Python standard library only; pdftotext reads the
corpus PDFs, as scripts/corpus.py does.
"""
import argparse
import collections
import importlib.util
import json
import os
import re
import subprocess
import sys
import unicodedata

HERE = os.path.dirname(os.path.abspath(__file__))
Finding = collections.namedtuple('Finding', 'file line code level msg')


def _load(name, filename):
    spec = importlib.util.spec_from_file_location(
        name, os.path.join(HERE, filename))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


# Reuse, do not re-implement: the block parser and the hash are sync.py's
# (so a STALE here means the same as a STALE there), the bib parser is
# cite-check.py's and the measurement registry is data-check.py's.
sync = _load('_tc_sync', 'sync.py')
citecheck = _load('_tc_citecheck', 'cite-check.py')
datacheck = _load('_tc_datacheck', 'data-check.py')

LIST_KEYS = ('ev',)          # a continuation line is a NEW item
CITE = re.compile(r'\\cite(?:\[[^\]]*\])?\{([^}]+)\}')
MEAS = re.compile(r'\\meas\{([^}]+)\}')
# The groups of measurements.tex: an experiment, or the two that set up and
# describe the campaign.
MEASGROUP = re.compile(r'\bE\d\b|\bthe (?:pilot|testbed)\b')
FIGIN = re.compile(r'\\input\{figures/src/([^}]+?)(?:\.tex)?\}')
FL = re.compile(r'\\fl\{([^}]+)\}')
DEFLABEL = re.compile(r'\\deflabel\{([^}]+)\}\{((?:[^{}]|\{[^{}]*\})*)\}')
HEADING = re.compile(
    r'\s*\\(?:chapter|section|subsection|subsubsection)\*?\s*(?:\[[^\]]*\]\s*)?'
    r'\{(?:[^{}]|\{(?:[^{}]|\{[^{}]*\})*\})*\}\s*(?:\\label\{[^}]*\}\s*)?')
READ = re.compile(r'(?<!UN)VERIFIED-(?:PDF|WEB)')
ANYVERIFIED = re.compile(r'(?<!UN)VERIFIED-')


def strip_comments(text):
    return re.sub(r'(?<!\\)%.*', '', text)


def split_ids(value):
    return [v for v in re.split(r'[\s,]+', value or '') if v]


# ------------------------------------------------------------ the graph file

Section = collections.namedtuple('Section', 'kind id line fields')
# What is meant as a header, well formed or not. An indented "[" can also
# continue a value, so there the kind must follow it.
TGHEADER = re.compile(r'^(?:\[|\s+\[(?:block|claim|figure)\s)')


def parse_tg(path, bad=None):
    """[Section] in file order. INI-like:

        [kind id]
        key = value
              continuation (joined, or a new item for the keys in LIST_KEYS)

    Lines that start with # or ; are comments. fields maps a key to a list
    of (value, line). A line that is none of these goes to the list bad as
    (line, text). The lines under a bad header belong to no section: they
    must not be read as part of the section above it."""
    out, cur, last, skip = [], None, None, False
    bad = [] if bad is None else bad
    if not os.path.exists(path):
        return out
    with open(path, encoding='utf-8') as f:
        for n, raw in enumerate(f, 1):
            line = raw.rstrip('\n')
            if not line.strip() or line.lstrip()[:1] in ('#', ';'):
                continue
            m = re.match(r'^\[(\w+)\s+([^\]\s]+)\]\s*$', line)
            if m:
                cur = Section(m.group(1), m.group(2), n,
                              collections.OrderedDict())
                out.append(cur)
                last, skip = None, False
                continue
            if TGHEADER.match(line):
                bad.append((n, line.strip()))
                cur, last, skip = None, None, True
                continue
            if skip:
                continue
            if line[:1].isspace() and last is not None:
                vals = cur.fields[last]
                if last in LIST_KEYS:
                    vals.append((line.strip(), n))
                else:
                    v, ln = vals[-1]
                    vals[-1] = ((v + ' ' + line.strip()).strip(), ln)
                continue
            m = re.match(r'^(\w+)\s*=\s*(.*)$', line)
            if m and cur is not None:
                last = m.group(1)
                cur.fields.setdefault(last, []).append((m.group(2).strip(), n))
            else:
                bad.append((n, line.strip()))
    return out


def first(sec, key):
    if sec is None:
        return ''
    vals = sec.fields.get(key)
    return vals[0][0] if vals else ''


# ------------------------------------------------------------ the chapter

Block = collections.namedtuple('Block', 'id body line kind digest cites meas figures')


def block_kind(body):
    text = strip_comments(body)
    if HEADING.fullmatch(text):      # a heading and nothing else
        return 'heading'
    if re.search(r'\\begin\{(?:table|figure)\*?\}|\\dgfigure', text):
        return 'float'
    return 'prose'


def read_blocks(tex):
    out = []
    for bid, _h, body, line in sync.parse(tex):
        text = strip_comments(body)
        cites = []
        for m in CITE.finditer(text):
            cites += split_ids(m.group(1))
        out.append(Block(bid, body, line, block_kind(body), sync.digest(body),
                         cites, MEAS.findall(text), FIGIN.findall(text)))
    return out


def labels(root):
    path = os.path.join(root, 'figures', 'labels-en.tex')
    out = {}
    if os.path.exists(path):
        with open(path, encoding='utf-8') as f:
            out = dict(DEFLABEL.findall(strip_comments(f.read())))
    return out


def figure_keys(root, name):
    path = os.path.join(root, 'figures', 'src', name + '.tex')
    if not os.path.exists(path):
        return None
    with open(path, encoding='utf-8') as f:
        return FL.findall(strip_comments(f.read()))


def figure_digest(root, name):
    """What the figure SAYS: its source and the English text of every label
    it uses. A changed label makes the figure stale, as a changed sentence
    makes its paragraph stale."""
    path = os.path.join(root, 'figures', 'src', name + '.tex')
    if not os.path.exists(path):
        return ''
    with open(path, encoding='utf-8') as f:
        src = f.read()
    lab = labels(root)
    parts = [src] + ['%s=%s' % (k, lab.get(k, '')) for k in FL.findall(src)]
    return sync.digest('\n'.join(parts))


# ------------------------------------------------------------ copies and quotes

TOKEN = re.compile(r'(?:[^\W_]|(?<=\d)\.(?=\d))+|[<>=\u2264\u2265\u2260]')


def tokens(text):
    """Words, numbers (with their decimal point) and comparison signs, in
    lower case. Layout is dropped: line breaks, end-of-line hyphenation,
    ligatures, typographic quotes, other punctuation."""
    text = unicodedata.normalize('NFKC', text or '').replace('\u00ad', '')
    for ascii_sign, sign in (('<=', '\u2264'), ('>=', '\u2265'), ('!=', '\u2260')):
        text = text.replace(ascii_sign, sign)
    return TOKEN.findall(text.lower())


def flat(text):
    """The tokens in one string, and where each one starts and ends. Two
    numbers stay apart ("6 0" is not "60")."""
    out, starts, ends, n, prev = [], set(), set(), 0, ''
    for t in tokens(text):
        if prev[-1:].isdigit() and t[0].isdigit():
            out.append(' ')
            n += 1
        starts.add(n)
        out.append(t)
        n += len(t)
        ends.add(n)
        prev = t
    return ''.join(out), starts, ends


def has_quote(text, quote):
    """Is the quote in the text, from the start of a word to the end of one?
    Spaces inside the quote do not count, because pdftotext splits words at
    a line end ("faul-/ty") and around superscripts."""
    q = flat(quote)[0]
    t, starts, ends = flat(text)
    i = t.find(q) if q else -1
    while i >= 0:
        if i in starts and i + len(q) in ends:
            return True
        i = t.find(q, i + 1)
    return False


_TEXT = {}


def copy_text(path):
    if path not in _TEXT:
        if path.lower().endswith('.pdf'):
            try:
                _TEXT[path] = subprocess.run(
                    ['pdftotext', '-q', path, '-'], capture_output=True,
                    text=True, timeout=120).stdout
            except (OSError, subprocess.SubprocessError):
                _TEXT[path] = None
        else:
            with open(path, encoding='utf-8', errors='replace') as f:
                _TEXT[path] = f.read()
    return _TEXT[path]


# ------------------------------------------------------------ the check

def check(chapter, root=None, repo=None):
    root = os.path.abspath(root or os.path.dirname(HERE))
    repo = os.path.abspath(repo or os.path.dirname(root))
    tex = os.path.join(root, 'content', 'en', chapter + '.tex')
    gpath = os.path.join(root, 'truth', chapter + '.tg')
    F = []

    def warn(path, line, code, msg, level='WARN'):
        F.append(Finding(os.path.relpath(path, root), line, code, level, msg))

    blocks = read_blocks(tex)
    bmap = {b.id: b for b in blocks}
    spath = os.path.join(root, 'truth', 'spine.tg')
    gbad, sbad = [], []
    graph = parse_tg(gpath, gbad)
    spine = {s.id for s in parse_tg(spath, sbad)}
    for path, bad in ((gpath, gbad), (spath, sbad)):
        for n, text in bad:
            warn(path, n, 'T11', 'not a section header, a key or a '
                 'continuation: "%s"' % text[:70])
    bib, _order = citecheck.parse_bib(os.path.join(root, 'bib', 'references.bib'))
    datacheck.REG = os.path.join(root, 'data', 'measurements.tex')
    registry = datacheck.registry() if os.path.exists(datacheck.REG) else {}

    entries, claims, figs = {}, collections.defaultdict(list), {}
    seen = set()
    for s in graph:
        if (s.kind, s.id) in seen:
            warn(gpath, s.line, 'T11', 'a second [%s %s]' % (s.kind, s.id))
        seen.add((s.kind, s.id))
        if s.kind == 'block':
            entries[s.id] = s
        elif s.kind == 'claim':
            claims[s.id.split('#')[0]].append(s)
        elif s.kind == 'figure':
            figs[s.id] = s
        else:
            warn(gpath, s.line, 'T11', 'unknown section kind "%s"' % s.kind)

    # -- every graph entry belongs to a block of the chapter (T03)
    for s in graph:
        bid = s.id.split('#')[0]
        if s.kind in ('block', 'claim') and bid not in bmap:
            warn(gpath, s.line, 'T03', '[%s %s]: the chapter has no block '
                 '"%s" (renamed or removed?)' % (s.kind, s.id, bid))

    for b in blocks:
        if b.kind == 'heading':
            continue
        e = entries.get(b.id)
        if e is None:
            warn(tex, b.line, 'T01', '%s: no entry in %s (no gist, no spine '
                 'link). Run --scaffold' % (b.id, os.path.basename(gpath)))
        else:
            if not first(e, 'gist'):
                warn(tex, b.line, 'T01', '%s: empty gist' % b.id)
            if first(e, 'hash') != b.digest:
                warn(tex, b.line, 'T02', '%s: STALE, the text changed after '
                     'the entry was made (hash %s, now %s). Re-read its gist '
                     'and claims' % (b.id, first(e, 'hash') or 'none', b.digest))
            links = split_ids(first(e, 'serves'))
            good = [x for x in links if x in spine]
            for x in links:
                if x not in spine:
                    warn(gpath, e.line, 'T11', '%s: serves "%s", which is not '
                         'in spine.tg' % (b.id, x))
            if not good:
                warn(tex, b.line, 'T08', '%s: serves no RQ, experiment or '
                     'chapter job of the spine' % b.id)

        # -- citations need claims (T04)
        claimed = set()
        for c in claims.get(b.id, []):
            claimed |= set(split_ids(first(c, 'cites')))
        for k in sorted(set(b.cites)):
            if k not in claimed:
                warn(tex, b.line, 'T04', '%s: \\cite{%s} with no claim that '
                     'cites it' % (b.id, k))

        # -- measurements need an experiment (T09)
        for k in b.meas:
            if k not in registry:
                warn(tex, b.line, 'T09', '%s: \\meas{%s} is not declared in '
                     'data/measurements.tex' % (b.id, k))
            elif not MEASGROUP.search(registry[k][2]):
                warn(tex, b.line, 'T09', '%s: \\meas{%s} sits in the group '
                     '"%s", which names no experiment' % (b.id, k, registry[k][2]))

        # -- figures: every label covered, and the figure is current (T10, T02)
        figkeys = {name: figure_keys(root, name) for name in b.figures}
        if any(keys is not None for keys in figkeys.values()):
            used = {k for keys in figkeys.values() for k in keys or []}
            for c in claims.get(b.id, []):
                for k in split_ids(first(c, 'covers')):
                    if k not in used:
                        warn(gpath, c.line, 'T11', '%s covers "%s", which %s '
                             'does not use' % (c.id, k, ' or '.join(figkeys)))
        for name, keys in figkeys.items():
            if keys is None:
                warn(tex, b.line, 'T11', '%s: figure source %s.tex not found'
                     % (b.id, name))
                continue
            fsec = figs.get(name)
            covered = set(split_ids(first(fsec, 'structural')))
            for c in claims.get(b.id, []):
                covered |= set(split_ids(first(c, 'covers')))
            missing = [k for k in dict.fromkeys(keys) if k not in covered]
            if missing:
                warn(tex, b.line, 'T10', '%s: %d statement(s) of %s with no '
                     'claim: %s' % (b.id, len(missing), name, ', '.join(missing)))
            if b.id in entries:
                now = figure_digest(root, name)
                was = first(fsec, 'fighash')
                if was != now:
                    warn(tex, b.line, 'T02', '%s: STALE figure %s: what it says '
                         'changed after the entry was made (fighash %s, now %s)'
                         % (b.id, name, was or 'none', now))

    # -- claims and their evidence (T05, T06, T07, T11)
    for bid, cl in claims.items():
        for c in cl:
            cites = split_ids(first(c, 'cites'))
            for k in cites:
                if k not in bib:
                    warn(gpath, c.line, 'T11', '%s cites "%s", not in '
                         'references.bib' % (c.id, k))
            evs = c.fields.get('ev', [])
            heads = [v.split('|')[0].split() for v, _ in evs if v]
            if not heads:
                warn(gpath, c.line, 'T05', '%s: a claim with no evidence' % c.id)
            else:
                if all(h[:1] == ['contradicts'] for h in heads):
                    warn(gpath, c.line, 'T05', '%s: no evidence supports the '
                         'claim, it is only contradicted' % c.id)
                for k in cites:
                    if not any(h[1:] == [k] for h in heads):
                        warn(gpath, c.line, 'T05', '%s cites "%s" with no '
                             'evidence from it' % (c.id, k))
            for raw, ln in evs:
                if raw:
                    check_evidence(c, raw, ln, gpath, repo, bib, warn)
    return F


def check_evidence(c, raw, ln, gpath, repo, bib, warn):
    parts = [p.strip() for p in raw.split('|')]
    if len(parts) < 4:
        warn(gpath, ln, 'T11', '%s: evidence needs "label key | copy | '
             'locator | quote"' % c.id)
        return
    head, copy, locator, quote = parts[0], parts[1], parts[2], '|'.join(parts[3:])
    hm = re.match(r'^(supports|contradicts)\s+(\S+)$', head)
    if not hm:
        warn(gpath, ln, 'T11', '%s: evidence must start "supports KEY" or '
             '"contradicts KEY", not "%s"' % (c.id, head))
        return
    key = hm.group(2)
    if hm.group(1) == 'contradicts':
        warn(gpath, ln, 'T05', '%s: %s contradicts the claim; the reviewer '
             'must weigh it' % (c.id, key), level='INFO')
    if not any(ch.isalnum() for ch in quote):
        quote = ''               # "?" or "...": a stub nobody filled in
    if locator == '@page' or not any(ch.isalnum() for ch in locator):
        warn(gpath, ln, 'T05', '%s: evidence from %s with no locator'
             % (c.id, key))      # the quote is still searched below
    if not quote:
        warn(gpath, ln, 'T05', '%s: evidence from %s with no quote'
             % (c.id, key))
        return

    note = ''
    if key != 'repo':
        e = bib.get(key)
        if e is None:
            warn(gpath, ln, 'T11', '%s: evidence from "%s", not in '
                 'references.bib' % (c.id, key))
            return
        note = citecheck.unwrap(e['fields'].get('verification', ''))

    # -- where the quote must be found
    if copy.startswith('corpus:'):
        path = os.path.join(repo, 'corpus', copy[len('corpus:'):])
    elif copy.startswith('repo:'):
        path = os.path.join(repo, copy[len('repo:'):])
    elif copy == 'note':
        path = None
    elif copy.startswith('web:'):
        warn(gpath, ln, 'T07', '%s: quote from %s is not machine-checked '
             '(web copy); the reviewer must open it' % (c.id, copy[4:]),
             level='INFO')
        path = False
    else:
        warn(gpath, ln, 'T11', '%s: unknown copy "%s" (corpus:, repo:, note, '
             'web:)' % (c.id, copy))
        return

    found = None
    if path is None:
        found = has_quote(note, quote)
    elif path:
        if not os.path.exists(path):
            warn(gpath, ln, 'T11', '%s: copy not found: %s' % (c.id, copy))
            return
        text = copy_text(path)
        if text is None:
            warn(gpath, ln, 'T11', '%s: cannot read %s' % (c.id, copy))
            return
        found = has_quote(text, quote)
    if found is False:
        warn(gpath, ln, 'T07', '%s: quote not found in %s: "%s"'
             % (c.id, copy, quote[:70]))

    # -- was the CONTENT of the source read? (T06)
    if key == 'repo':
        return
    if 'UNVERIFIED' in note and not ANYVERIFIED.search(note):
        warn(gpath, ln, 'T06', '%s: %s is UNVERIFIED in references.bib'
             % (c.id, key))
    elif not READ.search(note):
        if copy.startswith('corpus:') and found:
            warn(gpath, ln, 'T06', '%s: the bib note of %s records only the '
                 'reference data; the quote IS in the corpus copy, so add '
                 'VERIFIED-PDF to the note' % (c.id, key), level='INFO')
        else:
            warn(gpath, ln, 'T06', '%s: the bib note of %s does not record '
                 'that its content was read (no VERIFIED-PDF or VERIFIED-WEB)'
                 % (c.id, key))


# ------------------------------------------------------------ outline, scaffold

def _graph(root, chapter):
    graph = parse_tg(os.path.join(root, 'truth', chapter + '.tg'))
    entries = {s.id: s for s in graph if s.kind == 'block'}
    figs = {s.id: s for s in graph if s.kind == 'figure'}
    claims = collections.defaultdict(list)
    for s in graph:
        if s.kind == 'claim':
            claims[s.id.split('#')[0]].append(s)
    return entries, claims, figs


def outline(chapter, root):
    tex = os.path.join(root, 'content', 'en', chapter + '.tex')
    entries, _claims, _figs = _graph(root, chapter)
    for b in read_blocks(tex):
        if b.kind == 'heading':
            m = re.search(r'\\(?:chapter|section|subsection)\*?(?:\[[^\]]*\])?'
                          r'\s*\{(?:\\raggedright\s*)?([^}]*)\}',
                          strip_comments(b.body))
            print('\n== %s' % (m.group(1).strip() if m else b.id))
            continue
        e = entries.get(b.id)
        gist, serves = first(e, 'gist'), first(e, 'serves')
        print('%5d  %-30s %s%s' % (b.line, b.id, gist or '— NO GIST —',
                                   ('   [%s]' % serves) if serves else ''))


def scaffold(chapter, root):
    """Stubs for the blocks that have no entry or a stale one. Unchanged
    blocks are skipped, so a rerun after an edit costs only the edit."""
    tex = os.path.join(root, 'content', 'en', chapter + '.tex')
    entries, claims, figs = _graph(root, chapter)
    n = 0
    for b in read_blocks(tex):
        if b.kind == 'heading':
            continue
        e = entries.get(b.id)
        figstale = [f for f in b.figures
                    if first(figs.get(f), 'fighash') != figure_digest(root, f)]
        if e and first(e, 'hash') == b.digest and not figstale:
            continue
        n += 1
        print('# %s:%d  %s' % (os.path.basename(tex), b.line,
                               'STALE: re-read the claims below' if e else 'NEW'))
        print('[block %s]' % b.id)
        print('hash   = %s' % b.digest)
        print('gist   = %s' % first(e, 'gist'))
        print('serves = %s' % first(e, 'serves'))
        have = {}
        for c in claims.get(b.id, []):
            for k in split_ids(first(c, 'cites')):
                have.setdefault(k, c.id)
        i = len(claims.get(b.id, []))
        for k in dict.fromkeys(b.cites):
            if k in have:
                print('# %s: cites = %s (re-read its evidence)' % (have[k], k))
                continue
            i += 1
            print('\n[claim %s#%d]\nsays  =\ncites = %s\nev    = supports %s | '
                  '? | ? | ?' % (b.id, i, k, k))
        for f in b.figures:
            print('\n[figure %s]\nfighash    = %s\nstructural = %s\n# labels: %s'
                  % (f, figure_digest(root, f), first(figs.get(f), 'structural'),
                     ' '.join(dict.fromkeys(figure_keys(root, f) or []))))
        print()
    print('# %d block(s) need an entry' % n)


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('chapter', help='e.g. ch1 (content/en/ch1.tex)')
    ap.add_argument('--root', help='the thesis folder (default: ..)')
    ap.add_argument('--repo', help='the repository (default: root/..)')
    ap.add_argument('--outline', action='store_true')
    ap.add_argument('--scaffold', action='store_true')
    ap.add_argument('--json', action='store_true')
    a = ap.parse_args()
    root = os.path.abspath(a.root or os.path.dirname(HERE))
    if not os.path.exists(os.path.join(root, 'content', 'en', a.chapter + '.tex')):
        print('no such chapter: content/en/%s.tex' % a.chapter, file=sys.stderr)
        return 2
    if a.outline:
        outline(a.chapter, root)
        return 0
    if a.scaffold:
        scaffold(a.chapter, root)
        return 0
    F = check(a.chapter, root, a.repo)
    F.sort(key=lambda x: (x.file, x.line, x.code))
    if a.json:
        print(json.dumps([x._asdict() for x in F], ensure_ascii=False, indent=2))
    else:
        for x in F:
            print('%s:%d: [%s/%s] %s' % (x.file, x.line, x.code, x.level, x.msg))
        nw = sum(1 for x in F if x.level == 'WARN')
        print('\n  findings: %d  (WARN %d · INFO %d)' % (len(F), nw, len(F) - nw))
        c = collections.Counter(x.code for x in F if x.level == 'WARN')
        if c:
            print('  WARN by code: %s' % dict(sorted(c.items())))
    return 1 if any(x.level == 'WARN' for x in F) else 0


if __name__ == '__main__':
    sys.exit(main())
