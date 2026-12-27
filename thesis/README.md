# Evolution and Comparison of Consensus Protocols in Distributed Systems

Diploma thesis · Department of Informatics and Computer Engineering,
University of West Attica · Panagiotis Dampanis (711070095) ·
Supervisor: Prof. Grammati Pantziou

One source tree produces **four documents**:

| file | what it is |
|------|------------|
| `thesis-en.pdf`  | the English edition, typeset with XeLaTeX |
| `thesis-el.pdf`  | the Greek edition, same source tree |
| `docx/build/thesis-en.docx` | the English edition as a real Word file |
| `docx/build/thesis-el.docx` | the Greek edition as a real Word file |

English is the master language. Greek follows it, and a tool says how
far behind it is (see `docs/SYNC.md`).

## Build

```
make            both PDFs
make docx       both .docx files (run make first)
make all        all four, then every check
make check      the source checks, nothing built (not the .docx checks)
make check-en   the English checks that stop on an error
```

Needs: XeLaTeX with `polyglossia`, `latexmk`, `pandoc`, `python-docx`,
`docxcompose`, `lxml`, and LibreOffice (`soffice`) for filling the table
of contents. The PDF uses the CMU fonts (TeX Live `cm-unicode`, or
`fonts-cmu` on Debian/Ubuntu); without them it falls back to the Word
look in Times New Roman or Liberation Serif. See `docs/FORMAT.md`.

Without a local TeX, build the PDFs in Docker (from the repository root):

```
docker build -t thesis-tex thesis/docker
cd thesis && docker run --rm --user "$(id -u):$(id -g)" -v "$PWD:/thesis" thesis-tex make
```

## Why the .docx exists

The department accepts a Word file. Producing one from LaTeX usually
means a document where every number — "1.2", "Figure 2.3", "[14]" — is
typed text, so the first hand edit silently breaks the rest.

This one is not that. In `docx/build/thesis-*.docx`:

- headings are numbered by a Word multilevel list bound to Heading 1/2/3;
- captions are `SEQ` fields that restart in each chapter;
- cross-references are `REF` fields pointing at bookmarks;
- the table of contents and both lists are `TOC` fields;
- every field carries the number LaTeX computed as its **cached result**,
  so the document reads correctly before anyone presses F9.

Insert a section by hand in Word and everything after it renumbers
itself. That is what the Guidelines ask for, and it is checked (V18).

## The layout

```
main-en.tex  main-el.tex   one per edition; the page order lives here
content/en/  content/el/   the chapters. English is written first
frontmatter/               meta.tex + the preliminary pages, per edition
figures/src/               the figures. Geometry only — no text
figures/labels-*.tex       the text of the figures, one file per language
style/                     the class setup and THE diagram standard
data/                      measurements register, abbreviations
bib/references.bib         every entry carries how it was verified
truth/                     per chapter: which evidence supports which claim
tools/                     the checks (see below)
docx/                      the LaTeX -> Word pipeline
docs/SYNC.md               how the two editions stay level
```

## The checks

`make check` runs the checks in this table up to `mainparity.py`. Run
`make docx-check` and `make docx-selftest` for the last two, and
`python3 tools/truth-check.py ch1` (one chapter) for the evidence graph.

| tool | question it answers |
|------|--------------------|
| `sync.py`         | which Greek blocks are behind the English |
| `parity.py`       | do the two editions make the same commitments |
| `diagram-check.py`| is there still exactly one diagram standard |
| `data-check.py`   | which of your measurements are still missing |
| `latex-check.py`  | LaTeX mechanics, per edition |
| `cite-check.py`   | citations, and whether unverified ones are marked |
| `quote-check.py`  | is a sentence of a source paper used without quotation marks |
| `explain-check.py`| does the structure make explanation possible |
| `ste-check.py`    | English prose against Simplified Technical English |
| `ate-check.py`    | the Greek mirror of the above |
| `mainparity.py`   | do the two editions have the same page order |
| `truth-check.py`  | does every claim of an English chapter have current evidence |
| `docx/verify.py`  | 16 checks: does the .docx say the same as the PDF |
| `docx/selftest.py`| damages the .docx 16 ways; each check must catch its own |

**Run `make check-en` after every change in a chapter.** `quote-check.py`
fails on 7 or more words that are the same as in a PDF of `corpus/` and
are not in quotation marks, and on a quotation with no `\cite` in its
sentence. Fixed terms and titles go in `data/quote-allow.tsv`, with a
reason. Without the PDFs it prints NOT CHECKED and passes.

That last one matters more than it looks. A check that cannot fail is
worse than no check, because it produces confidence instead of
information. Three of these checks were once exactly that, and the
self-test is what found them.

**Which target fails.** `make check` reports and always exits 0, so one
noisy linter cannot stop you working. `make check-strict` is the one for
CI (today it fails, because the Greek is behind; use `make check-en`):
it exits non-zero on a stale block, a parity difference, a page order
that differs between the editions, a broken diagram standard, an
undeclared measurement, a bad citation or an unquoted copy.

## Two rules this thesis follows

**No number that was not measured.** A figure that does not exist yet
cannot be typed into the text at all: it is declared in
`data/measurements.tex` and used as `\meas{key}`, which prints
**[PENDING]** until the value is filled in. `make data` lists what is
still outstanding, grouped by the research question that needs it. See
`docs/MEASUREMENTS.md`.

**Nothing unsourced.** Every bibliography entry records how its data
were verified: from the article, from an index through the DOI, or not
at all. A source whose data could not be verified is marked `\unver` at
**every point where it is used**, and `cite-check.py` fails if one is
not. `\grey` marks grey literature and `\prep` marks preprints, the same
way.

## Where to look next

`docs/MEASUREMENTS.md` — which sentence of the thesis is waiting for
which benchmark number, and which diagram each measurement becomes.

`docs/REVIEW.md` — what two independent reviews found, what was fixed,
and what is still open. The open list is the one to read before a
defence: it is written as the questions a committee will ask.

`docs/SYNC.md` — how the two editions stay level.

`docs/FORMAT.md` — what each part must look like (front matter, body,
figures, tables, back matter), and the format decisions still open.

## Status

The English chapters 1 to 8 have text. The sentences that wait for measured
numbers print [PENDING], and the abstract keeps a marked placeholder for the
findings. The Greek edition is behind: `make sync` lists what to translate.
`make data` lists the numbers that the campaign must still produce.
