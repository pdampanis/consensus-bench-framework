#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""quote-check: no sentence of a source paper without quotation marks.

Compares the prose of every %%blk block with the text of every PDF in
corpus/. A run of --min or more equal words is a finding:

  Q00  a PDF that pdftotext cannot read
  Q01  the run is not in quotation marks
  Q02  the run is quoted, and its sentence has no \\cite
  Q03  a line of the allow list with no reason, or that matches nothing

Words are letters and digits in lower case; a hyphenated compound is one
word. Comments, commands, math, tikz and tables are not prose; captions
and footnotes are. The allow list (data/quote-allow.tsv: phrase, TAB,
reason) is for fixed technical terms and titles only: it excuses a run
only when the whole run lies inside the phrase.

    python3 tools/quote-check.py content/en/*.tex

Exit code 1 if a WARN is found. Without any PDF in the corpus nothing can
be compared: the tool says NOT CHECKED and exits 0.
"""
import argparse
import importlib.util
import os
import re
import sys
import unicodedata

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    '_qc_truth', os.path.join(HERE, 'truth-check.py'))
truth = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(truth)
read_source = truth.copy_text          # pdftotext; None if it fails
sync = truth.sync

MIN_SOURCE_WORDS = 100                 # less than this: a scan, or broken

# Markers left in the cleaned text.
CITE, OPEN, CLOSE, BARRIER, STOP = '\x01', '\x02', '\x03', '\x04', '\x05'
WORD = re.compile(r'[^\W_]+(?:-[^\W_]+)*|[\x01-\x05]')

SKIPPED_ENVS = ('tikzpicture', 'dgflow', 'tabular', 'tabularx', 'longtable',
                'equation', 'align', 'gather', 'multline', 'displaymath',
                'lstlisting', 'verbatim')
DROP_ARGS = {'ref': 1, 'eqref': 1, 'pageref': 1, 'autoref': 1, 'label': 1,
             'input': 1, 'includegraphics': 1, 'vspace': 1, 'hspace': 1,
             'url': 1, 'href': 1, 'setlength': 2, 'setstretch': 1,
             'arabic': 1, 'alph': 1, 'roman': 1, 'color': 1}
HEADINGS = ('chapter', 'section', 'subsection', 'subsubsection', 'paragraph')


# ------------------------------------------------------------ TeX to prose

def _blank(text):
    """Removed text keeps its line breaks, so that line numbers hold."""
    return re.sub(r'[^\n]+', ' ', text)


def _group(s, i, pair='{}'):
    """(start, end) of the group that opens at s[i:], after spaces."""
    while i < len(s) and s[i] in ' \t\n':
        i += 1
    if i >= len(s) or s[i] != pair[0]:
        return None
    depth = 0
    for j in range(i, len(s)):
        if s[j] == pair[0] and s[j - 1] != '\\':
            depth += 1
        elif s[j] == pair[1] and s[j - 1] != '\\':
            depth -= 1
            if not depth:
                return i, j + 1
    return None


def _command(s, names, repl):
    """Calls repl(s, end_of_name) for every \\name; it returns the new text
    and the position in s where the command ends."""
    out, last = [], 0
    for m in re.finditer(r'\\(%s)(?![a-zA-Z])\*?' % '|'.join(names), s):
        if m.start() < last:
            continue
        new, end = repl(s, m)
        out += [s[last:m.start()], new]
        last = end
    out.append(s[last:])
    return ''.join(out)


def _drop(s, i, nargs):
    """The position after the optional and the first nargs arguments."""
    for _ in range(nargs):
        while True:
            opt = _group(s, i, '[]')
            if not opt:
                break
            i = opt[1]
        arg = _group(s, i)
        if not arg:
            break
        i = arg[1]
    return i


def _cite(s, m):
    end = _drop(s, m.end(), 1)
    return CITE + _blank(s[m.end():end]), end


def _dropped(s, m):
    end = _drop(s, m.end(), DROP_ARGS[m.group(1)])
    return ' ' + _blank(s[m.end():end]), end


def _dgfigure(s, m):
    """{label}{short caption}{caption}{body}: only the captions are prose."""
    out, i = [], m.end()
    for n in range(4):
        g = _group(s, i)
        if not g:
            break
        keep = s[g[0] + 1:g[1] - 1] if n in (1, 2) else _blank(s[g[0]:g[1]])
        out += [_blank(s[i:g[0]]), STOP, keep, STOP]
        i = g[1]
    return ''.join(out), i


def _skip_env(m):
    """A table or a drawing: nothing of it, except captions and footnotes."""
    env, out, last = m.group(0), [BARRIER], 0
    for c in re.finditer(r'\\(?:caption|footnote)(?![a-zA-Z])', env):
        i = c.end()
        opt = _group(env, i, '[]')
        g = _group(env, opt[1] if opt else i)
        if c.start() < last or not g:
            continue
        out += [_blank(env[last:g[0]]), env[g[0]:g[1]], BARRIER]
        last = g[1]
    out.append(_blank(env[last:]))
    return ''.join(out)


def _enquote(s, m):
    g = _group(s, m.end())
    if not g:
        return ' ', m.end()
    return OPEN + s[g[0] + 1:g[1] - 1] + CLOSE, g[1]


def _heading(s, m):
    i = m.end()
    opt = _group(s, i, '[]')
    g = _group(s, opt[1] if opt else i)
    if not g:
        return ' ', i
    return STOP + _blank(s[i:g[0]]) + s[g[0] + 1:g[1] - 1] + STOP, g[1]


def prose(body):
    """The prose of a block, with the markers, line breaks unchanged."""
    s = re.sub(r'(?<!\\)%.*', '', body)
    s = re.sub(r'\\begin\{(%s)(\*?)\}.*?\\end\{\1\2\}' % '|'.join(SKIPPED_ENVS),
               _skip_env, s, flags=re.S)
    s = re.sub(r'(?<!\\)\\\[.*?\\\]|\\\(.*?\\\)|(?<!\\)\$\$?.*?(?<!\\)\$\$?',
               lambda m: _blank(m.group(0)), s, flags=re.S)
    s = _command(s, ['cite'], _cite)
    s = _command(s, ['dgfigure'], _dgfigure)
    s = _command(s, ['enquote'], _enquote)
    s = _command(s, HEADINGS, _heading)
    s = re.sub(r'``((?:(?!``).)*?)\'\'', OPEN + r'\1' + CLOSE, s, flags=re.S)
    s = re.sub('\u201c([^\u201c\u201d]*)\u201d', OPEN + r'\1' + CLOSE, s)
    s = re.sub(r'\\begin\{(quot(?:e|ation))\}', OPEN, s)
    s = re.sub(r'\\end\{(quot(?:e|ation))\}', CLOSE, s)
    s = _command(s, list(DROP_ARGS), _dropped)
    s = re.sub(r'\\(?:begin|end)\{[^}]*\}(?:\[[^\]]*\])?', STOP, s)
    s = re.sub(r'\\meas\{[^}]*\}', BARRIER, s)
    s = re.sub(r'\\item(?![a-zA-Z])', STOP, s)
    s = re.sub(r'\\[-/]|\{\}', '', s)                     # inside a word
    s = re.sub(r'\\[\'"`^~=.]\{?([a-zA-Z])\}?', r'\1', s)  # accents
    s = re.sub(r'\\[a-zA-Z]+\*?|\\.', ' ', s, flags=re.S)
    return re.sub(r'~|---?', ' ', s)


ABBREV = re.compile(r'(?:\b(?:al|e\.g|i\.e|vs|cf|Fig|Sec|resp)|\b[A-Z])$')
END = re.compile(r'[.?!][\x03)\]}]*(?:[ \t\n]*\x01)*(?=\s+[A-Z\x02\x05{]|\s*$)')


def _sentences(text):
    """Marks every end of a sentence with STOP."""
    def mark(m):
        if ABBREV.search(text[max(0, m.start() - 8):m.start()]):
            return m.group(0)
        return m.group(0) + STOP
    return re.sub(r'\n[ \t]*(?=\n)', STOP + '\n', END.sub(mark, text))


class Words:
    """The words of one block, and for each: the form shown, the line,
    whether it is quoted and in which sentence it is."""

    def __init__(self, body, line):
        text = _sentences(unicodedata.normalize('NFKC', prose(body)))
        self.norm, self.shown, self.line = [], [], []
        self.quoted, self.sentence = [], []
        self.cited = set()
        quoted, sentence, pos = 0, 0, 0
        for m in WORD.finditer(text):
            t = m.group(0)
            line += text.count('\n', pos, m.start())
            pos = m.start()
            if t == CITE:
                self.cited.add(sentence)
            elif t == OPEN:
                quoted += 1
            elif t == CLOSE:
                quoted -= 1
            elif t == STOP:
                # a quotation can hold several sentences
                if not quoted:
                    sentence += 1
            else:
                self.norm.append(t.lower().replace('-', ''))
                self.shown.append(t.lower())
                self.line.append(line)
                self.quoted.append(quoted > 0)
                self.sentence.append(sentence)


def source_words(text):
    """The words of a source. A word split over a line end is one word."""
    text = unicodedata.normalize('NFKC', text).replace('\u00ad', '')
    text = text.replace('\u2010', '-').replace('\u2011', '-')
    text = re.sub(r'(?<=[^\W_])-[ \t]*\n\s*(?=[^\W_])', '-', text)
    text = text.replace('-\n', '-')
    return [t.lower().replace('-', '') for t in WORD.findall(text)]


# ------------------------------------------------------------ the comparison

def runs_of(blocks, sources, n):
    """For each block: {(start, end): source name}, the maximal runs of at
    least n words that are also in a source."""
    want = {}
    for b in blocks:
        for i in range(len(b.norm) - n + 1):
            want[tuple(b.norm[i:i + n])] = []
    for name, src in sources:
        for j in range(len(src) - n + 1):
            hit = want.get(tuple(src[j:j + n]))
            if hit is not None:
                hit.append((name, src, j))
    out = []
    for b in blocks:
        w, runs = b.norm, {}
        for i in range(len(w) - n + 1):
            for name, src, j in want[tuple(w[i:i + n])]:
                if i and j and w[i - 1] == src[j - 1]:
                    continue                       # not the start of a run
                k = n
                while i + k < len(w) and j + k < len(src) and w[i + k] == src[j + k]:
                    k += 1
                runs.setdefault((i, i + k), name)
        out.append(runs)
    return out


def read_allow(path):
    """[[line, words, used]], and the lines that have no reason."""
    entries, bad = [], []
    if os.path.exists(path):
        with open(path, encoding='utf-8') as f:
            for num, line in enumerate(f, 1):
                if not line.strip() or line.startswith('#'):
                    continue
                phrase, _tab, reason = line.rstrip('\n').partition('\t')
                if reason.strip():
                    entries.append([num, source_words(phrase), False])
                else:
                    bad.append(num)
    return entries, bad


def allowed(b, start, end, entries):
    found = False
    for e in entries:
        k = len(e[1])
        for i in range(max(0, end - k), start + 1):
            if k and b.norm[i:i + k] == e[1]:
                e[2] = found = True
                break
    return found


def findings(b, runs, n, entries):
    """[(start, end, source, code)]: one per group of overlapping runs."""
    groups, reach = [], -1
    for (start, end), name in sorted(runs.items()):
        if start >= reach:
            groups.append([])
        groups[-1].append((start, end, name))
        reach = max(reach, end)
    out = []
    for group in groups:
        bad = []
        for start, end, name in group:
            if allowed(b, start, end, entries):
                continue
            inside = [i for i in range(start, end) if b.quoted[i]]
            if end - start - len(inside) >= n:
                bad.append((start, end, name, 'Q01'))
            elif any(b.sentence[i] not in b.cited for i in inside):
                bad.append((start, end, name, 'Q02'))
        if bad:
            out.append(min(bad, key=lambda r: (r[3], r[0] - r[1], r[0])))
    return out


WHY = {'Q01': 'the same words as in the source, not in quotation marks',
       'Q02': 'quoted, and no \\cite in the sentence'}


def main(argv=None):
    root = os.path.dirname(HERE)
    ap = argparse.ArgumentParser()
    ap.add_argument('files', nargs='+')
    ap.add_argument('--corpus', default=os.path.join(os.path.dirname(root), 'corpus'))
    ap.add_argument('--min', type=int, default=7, help='words (default 7)')
    ap.add_argument('--allow', default=os.path.join(root, 'data', 'quote-allow.tsv'))
    a = ap.parse_args(argv)

    pdfs = sorted(f for f in (os.listdir(a.corpus) if os.path.isdir(a.corpus) else [])
                  if f.lower().endswith('.pdf'))
    if not pdfs:
        print('  NOT CHECKED: no source PDFs in %s' % a.corpus)
        return 0

    warns = 0
    sources = []
    for name in pdfs:
        text = read_source(os.path.join(a.corpus, name))
        if text is None:
            print('%s:1: [Q00/WARN] pdftotext cannot read this source'
                  % os.path.join(a.corpus, name))
            warns += 1
            continue
        words = source_words(text)
        if len(words) < MIN_SOURCE_WORDS:
            print('  NOTE: almost no text in %s, it is not compared' % name)
        sources.append((name, words))

    where, blocks = [], []
    for path in a.files:
        with open(path, encoding='utf-8') as f:
            src = f.read()
        parsed = sync.parse(path)
        mark = sync.BLOCK.search(src)
        head = src[:mark.start()] if mark else src
        for bid, _h, body, line in [('(no block)', None, head, 1)] + parsed:
            where.append((path, bid))
            blocks.append(Words(body, line))

    entries, bad = read_allow(a.allow)
    for (path, bid), b, runs in zip(where, blocks, runs_of(blocks, sources, a.min)):
        for start, end, name, code in findings(b, runs, a.min, entries):
            print('%s:%d: [%s/WARN] %s: %s (%d words): "%s" <- %s'
                  % (path, b.line[start], code, bid, WHY[code], end - start,
                     ' '.join(b.shown[start:end]), name))
            warns += 1
    for num in bad:
        print('%s:%d: [Q03/WARN] the line has no reason (phrase TAB reason)'
              % (a.allow, num))
        warns += 1
    for num, _w, used in entries:
        if not used:
            print('%s:%d: [Q03/WARN] the phrase matches nothing any more'
                  % (a.allow, num))
            warns += 1

    print('  quote-check: %d WARN, %d sources, %d files, --min %d'
          % (warns, len(sources), len(a.files), a.min))
    return 1 if warns else 0


if __name__ == '__main__':
    sys.exit(main())
