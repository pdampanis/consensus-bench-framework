# corpus/

The source papers of the thesis (PDF). `thesis/bib/references.bib` marks a source
`VERIFIED-PDF` when its statements were checked against the file here.

## Steps
Run from the repository root.
1. Check the files against the list and the bibliography:
   `python3 scripts/corpus.py verify`. The last line says `0 problem(s)`. `WARN` lines can stay.
2. See which sources are not here: `python3 scripts/corpus.py fetch --dry-run`.
   Without `--dry-run` it downloads the open-access ones (arXiv, IACR) only.
3. After you add or replace a PDF: `python3 scripts/corpus.py manifest` (needs `pdftotext`),
   then fill the `bibkey` column of `MANIFEST.tsv` and run step 1.

## Files
| File | What it is |
|---|---|
| `*.pdf` | the papers |
| `MANIFEST.tsv` | per file: checksum, size, identifier, title and bibliography key |
