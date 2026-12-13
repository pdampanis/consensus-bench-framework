# analysis/ — the offline analysis pipeline (M6.4 foundation)

`analyse.py` (Python 3.9+, stdlib only) turns a collected results tree into
per-run and per-cell CSV tables. It is the in-repo successor the F15 finding
asked for; the Holm-corrected pairwise tests, ECDFs, and the eight figures
build ON these tables in later increments.

```bash
python3 analyse.py --selftest                 # end-to-end check, no inputs needed
python3 analyse.py ~/thesis-data/<archive>/results --out analysis-out
```

A run enters the tables only if all of these hold (plan task 3.1):
`environment=hetzner`, `status=complete`, `validity.json` says valid,
`plan.tsv` lists its `run_id`, and `SHA256SUMS` lists its `manifest.json`.
`plan.tsv` and `SHA256SUMS` are read from the results root, else from its
parent (the archive directory). `--include-env ENV` (repeatable) also admits
runs of another environment, e.g. `compose` for the dress rehearsal. Never
use it for thesis figures.

Outputs in `--out`:
- `runs.csv` — one row per included run (identity, throughput mean + CoV,
  point latency stats, failover_ms when present).
- `cells.csv` — one row per cell. A cell is (system, scenario, size,
  conflict, rate, durability, client_routing, warmup, duration): a variant
  or a different run length is never pooled with the default. Columns:
  n, throughput median/mean + 95% bootstrap CI (10k resamples, seed 42),
  mean-latency mean + CI, and **per-run p50/p99 SPREADS** — deliberately
  not averages (methodology §3: percentiles are pooled via histogram
  merge, never averaged; pooling needs `pip install hdrhistogram` and
  lands with the figures increment).
- `excluded.csv` — every excluded run WITH its reason. Nothing is dropped
  silently, ever.

The committed sample (`../docs/examples/sample-results`) is a laptop run
with no `validity.json`, `plan.tsv` or `SHA256SUMS`, so the rules above
exclude it — that is the point: laptop data never enters a figure.
