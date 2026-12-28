# The campaign of December 2026, as planned before its first run

`campaign.tsv` holds the 279 runs in their order: 8 blocks, shuffled with seed 20261228.
It was made before the first run, with this command:

```bash
python3 scripts/gen_plan.py --matrix campaign/matrix.yaml \
    --rates campaign/pilot-2026-12/rates-e1.json --seed 20261228 \
    --out campaign.tsv --inventory deploy/inventory.env
```

The speeds come from the pilot (`../pilot-2026-12/`). To run it on servers of your own:

```bash
scripts/aws/deploy.sh '+36 hours'      # billing starts
scripts/aws/setup.sh
scripts/aws/run_plan.sh campaign/campaign-2026-12/campaign.tsv campaign campaign/pilot-2026-12/rates-e1.json
```

All steps, with the copy and the end of the servers: `docs/REPLICATE.md`.

What ran and what it showed: [REPORT.md](REPORT.md). Every event, block by block: [DIARY.md](DIARY.md).
