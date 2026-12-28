# The figures: how to make each one again

The list of figures and their software is in `../data/figure-software.tex`;
the line under each figure comes from it. A new figure needs an entry, or
the build stops. Run the commands below in `thesis/`, unless a step says
"at the root of the repository". `ARCHIVES` is the folder of the archives of
results (`thesis-archives`). It is not in the repository; only read from it.

## 1. A drawing (`src/fig-*.tex`)

Needs XeLaTeX with TikZ and PGFPlots.

1. See one drawing: `make figure FIG=fig-smr` writes
   `figures/out/fig-smr-en.pdf`. Add `FIGLANG=el` for the Greek words.
2. Change a word: a drawing holds no words, only keys such as
   `\fl{smr.clients}`. Edit the text of the key in `labels-en.tex` (and in
   `labels-el.tex`), then run step 1.
3. Change a box: in `src/fig-smr.tex`, a box is a line such as
   `\draw[dgbox] (4.225,0.3) rectangle (6.225,-0.3);`. The two pairs are
   opposite corners (x, y; y grows upwards). The text of the box is the
   `\node at (...)` line after it. Move an arrow that ends on the box too.
4. Colours, line widths and box styles are in `../style/diagrams.tex`.
   A change there changes every drawing.
5. Put it in the thesis: `make thesis-en.pdf`.
6. A sequence diagram (Chapters 3 and 4) uses the `sq*` styles of
   `../style/diagrams.tex`: `\sqlife{x}{y}{name}` for a lifeline, `sqmsg` and
   `sqtext` for a message, `\pic {dgnum=1}` for the number of a step. The text
   uses the same numbers. `\sqvotes{senders}{receivers}{y}{y'}` draws a step
   in which every node sends to every other node.

## 2. The plots of Chapter 6 (`results/fig-*.pdf`)

Needs Python with `matplotlib`, `pillow` and `hdrhistogram` (used here:
Python 3.12.3, matplotlib 3.11.2, Pillow 13.0.0, hdrhistogram 0.10.8).
At the root of the repository:

    python3 thesis/figures/results/plot_results.py ARCHIVES

It reads `ARCHIVES/campaign`, `ARCHIVES/analysis` and other folders of the
archive, and takes about 30 seconds. It writes the five plots, the five
dashboard panels and the Chapter 6 values of `../data/measurements.tex`.
`scripts/rebuild_results.sh ARCHIVES` also makes the tables of `ARCHIVES/analysis`
again first, from the raw runs, and takes about a minute.
To change a plot, edit `figures()` in that script. `git status` then shows
what changed.

## 3. A dashboard panel

The five panels of Chapter 6 (`results/graf-e*.png`) are cuts of the pictures
in `ARCHIVES/evidence/pictures`. `panels()` in `plot_results.py` names each
picture and its cut (left, top, right, bottom). `scripts/evidence.py` takes
such pictures; it needs Docker and Google Chrome.

To open a dashboard and take a panel picture by hand:

1. Start Grafana on a copy of the Prometheus database: step 3 of
   `../../observability/README.md`. The copy is of
   `ARCHIVES/campaign/<date>/prometheus-snapshot`. For the first block
   (27 December 2026, 04:12 to 06:42 UTC) use `2026-12-27T065034Z`.
2. Open `http://localhost:3000`, then Dashboards, then the dashboard of the
   system.
3. In the time picker, set the time zone to UTC and the times of the run.
   `ARCHIVES/evidence/index.csv` has the start and the end of each run.
4. In the menu of the panel, choose View. Take a screenshot.
5. Stop with `docker compose down` in `observability/offline`.

A screenshot by hand shows the same data, but its size differs. Do not put it
in place of a `graf-e*.png`: `plot_results.py` writes those files.

## 4. The panels of Appendix A (`evidence/*.png`)

`scripts/aws/capture.py` took the full pictures from the running servers.
They are in `ARCHIVES/evidence/live/<stage>/<time>/`. Each figure is a cut of
one of them, for example (ImageMagick):

    convert grafana_cb-etcd.png -crop 1175x733+20+884 +repage run-etcd.png

| Figure file | Stage and time | Picture | Cut |
|---|---|---|---|
| `run-etcd.png` | `campaign-etcd-n3-r75-b1/20261227T065628Z` | `grafana_cb-etcd.png` | `1175x733+20+884` |
| `run-paxos.png` | `campaign-paxos-n3-r75-b1/20261227T065806Z` | `grafana_cb-paxi-hs.png` | `1175x731+1205+143` |
| `run-epaxos.png` | `campaign-epaxos-n3-r75-b1-1/20261227T065458Z` | `grafana_cb-paxi-hs.png` | `1175x731+1205+143` |
| `run-cometbft.png` | `campaign-tendermint-n4-r75-b1/20261227T070051Z` | `grafana_cb-cometbft.png` | `1175x731+20+143` |
| `kill-etcd.png` | `campaign-etcd-n3-lk-r50-b1-1/20261227T065432Z` | `grafana_cb-etcd.png` | `1175x733+20+884` |
| `kill-cometbft.png` | `campaign-tendermint-n4-lk-r50-b1-3/20261227T065948Z` | `grafana_cb-cometbft.png` | `1175x733+1205+884` |
| `kill-paxos.png` | `campaign-paxos-n3-lk-r12-b1/20261227T065745Z` | `grafana_cb-paxi-hs.png` | `1175x731+20+143` |
| `aws-cpu.png` | `campaign-block1-aws/20261227T070244Z` | `cpu.png` | `1345x664+0+36` |

## 5. What cannot be made again

The servers are deleted.

- The full pictures of the live dashboards (section 4). The same data can be
  shown from the copy of the database (section 3), but the picture differs.
- The CloudWatch graph (`aws-cpu.png`). `capture.py` asked CloudWatch for the
  image and takes only servers that exist. The numbers are saved in
  `ARCHIVES/campaign-extra/cloudwatch/`.
- The picture of the EC2 console (`aws-servers.png`). It was taken on
  26 December 2026, 13:47 UTC, during the second deployment of the pilot. The
  columns with identifiers and addresses are cut out.
