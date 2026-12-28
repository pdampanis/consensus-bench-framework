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

English is the master language. Greek follows it.

## Build

```
make            both PDFs
make docx       both .docx files (run make first)
make all        all four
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
docx/                      the LaTeX -> Word pipeline
docs/                      the format rules and the list of measurements
```

## The checks

`make docx-check` compares each .docx with its PDF (16 checks), and `make docx-selftest`
damages the .docx 16 ways to prove that each check can fail.

## Two rules this thesis follows

**No number that was not measured.** A figure that does not exist yet
cannot be typed into the text at all: it is declared in
`data/measurements.tex` and used as `\meas{key}`, which prints
**[PENDING]** until the value is filled in. See `docs/MEASUREMENTS.md`.

**Nothing unsourced.** Every bibliography entry records how its data
were verified: from the article, from an index through the DOI, or not
at all. A source whose data could not be verified is marked `\unver` at
**every point where it is used**. `\grey` marks grey literature and `\prep` marks preprints, the same
way.

## Where to look next

`docs/MEASUREMENTS.md` — which sentence of the thesis is waiting for
which benchmark number, and which diagram each measurement becomes.

`docs/FORMAT.md` — what each part must look like (front matter, body,
figures, tables, back matter), and the format decisions still open.

## Status

The English chapters 1 to 8 have text. The sentences that wait for measured
numbers print [PENDING], and the abstract keeps a marked placeholder for the
findings. The Greek edition is behind: `make sync` lists what to translate.
`make data` lists the numbers that the campaign must still produce.
