# =====================================================================
#  One source tree, four documents.
#
#      make            both PDFs
#      make docx       both .docx  (needs the PDFs first — it reads their
#                                   .aux and .bbl for the numbering)
#      make all        all four
#
#  English is the master. Greek follows it.
# =====================================================================

LANGS   = en el
PDFS    = $(addprefix thesis-,$(addsuffix .pdf,$(LANGS)))
SOURCES = style/*.tex figures/src/*.tex figures/labels-*.tex \
          frontmatter/meta.tex data/*.tex bib/references.bib

.PHONY: all pdf figure docx docx-check docx-selftest clean distclean help

pdf: $(PDFS)

all: pdf docx

# --- PDF --------------------------------------------------------------
# latexmk runs xelatex and bibtex as many times as the cross-references
# need. -halt-on-error would stop at the first problem; nonstopmode gets
# a full log instead, which is what you want when a chapter is broken.
thesis-en.pdf: main-en.tex content/en/*.tex frontmatter/en/*.tex frontmatter/el/abstract.tex $(SOURCES)
	@latexmk -xelatex -interaction=nonstopmode -jobname=thesis-en main-en.tex

thesis-el.pdf: main-el.tex content/el/*.tex frontmatter/el/*.tex frontmatter/en/abstract.tex $(SOURCES)
	@latexmk -xelatex -interaction=nonstopmode -jobname=thesis-el main-el.tex

# --- One drawing ------------------------------------------------------
# figures/out/<FIG>-<FIGLANG>.pdf, for work on one drawing of figures/src/.
FIGLANG = en
figure:
	@test -f "figures/src/$(FIG).tex" || { echo "use: make figure FIG=fig-smr [FIGLANG=el]"; exit 1; }
	@mkdir -p figures/out
	@xelatex -interaction=nonstopmode -halt-on-error -output-directory=figures/out \
	  -jobname=$(FIG)-$(FIGLANG) "\def\figname{$(FIG)}\def\figlang{$(FIGLANG)}\input{figures/single}" \
	  >/dev/null || { grep -A5 '^!' figures/out/$(FIG)-$(FIGLANG).log; exit 1; }
	@echo figures/out/$(FIG)-$(FIGLANG).pdf

# --- Word -------------------------------------------------------------
docx: $(PDFS)
	@bash docx/build.sh en
	@bash docx/build.sh el

docx-check:
	@python3 docx/verify.py en
	@python3 docx/verify.py el

# Deliberately breaks each .docx and requires the matching check to
# notice. A check that cannot fail is worse than no check.
docx-selftest:
	@python3 docx/selftest.py en
	@python3 docx/selftest.py el

# --- Checks -----------------------------------------------------------
# Local tools, not in the repository. Nothing here is needed to build.
-include tools/checks.mk

# --- Housekeeping -----------------------------------------------------
clean:
	@latexmk -C -jobname=thesis-en main-en.tex >/dev/null 2>&1 || true
	@latexmk -C -jobname=thesis-el main-el.tex >/dev/null 2>&1 || true
	@rm -f thesis-*.bbl thesis-*.blg thesis-*.out thesis-*.run.xml
	@rm -rf figures/out/* docx/build/figtex-* docx/build/toc-*

distclean: clean
	@rm -rf docx/build

help:
	@echo "make          both PDFs"
	@echo "make docx     both .docx (run make first)"
	@echo "make figure FIG=fig-smr   one drawing as its own PDF"
	@echo "make all      everything"
