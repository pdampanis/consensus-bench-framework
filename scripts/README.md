# scripts/

The tools around the harness: start the servers, run plans, collect, stop. `scripts/aws/` holds
one-command wrappers. Run everything from the repository root. The AWS steps need
`export AWS_PROFILE=thesis` and `aws login` (`docs/REPLICATE.md`).

## Steps
1. Free checks on the laptop: `scripts/test_ops.sh`. You see `all ops cases pass`.
2. Start the servers (billing starts): `scripts/aws/deploy.sh '+12 hours'`. You see `apply rc 0`.
3. Set them up: `scripts/aws/setup.sh`. You see `preflight rc 0`.
4. Make a plan: see `campaign/README.md`.
5. Run it: `scripts/aws/run_plan.sh <plan.tsv> <out> [rates.json]`. You see `preflight rc 0, disk rc 0`.
   Watch it in a second terminal: `REMOTE_RESULTS=<out> scripts/campaign_watchdog.sh deploy/inventory.env`.
6. Collect: `REMOTE_RESULTS=<out> scripts/collect.sh deploy/inventory.env <dest>`, then
   `scripts/verify.sh <dest>/<UTC>`. You see `SAFE TO DESTROY`.
7. Stop the servers: `scripts/aws/close_session.sh <archive> [archive ...]`. You see `ZERO`.

## Files
| Step | Script | What it does |
|---|---|---|
| clone | `hooks/install.sh` | makes git use the hooks below |
| clone | `hooks/pre-commit` | refuses a commit with a secret or an unplanned golden change (golden: the expected server commands) |
| 1 | `test_ops.sh` | offline tests of the guard scripts |
| 1 | `test_render_obs_config.sh` | tests the Prometheus config renderer (needs `promtool`) |
| 1 | `test_check_alignment.sh` | tests the golden lock check |
| 1 | `hooks/test-pre-commit.sh` | tests the hook in a throwaway repository |
| 1 | `check_alignment.sh` | reports where goldens, corpus and thesis disagree |
| 1 | `corpus.py` | checks the source papers (`corpus/README.md`) |
| 2 | `aws/deploy.sh` | plans and applies the 9 servers |
| 3 | `aws/setup.sh` | runs the dead-man switch, monitoring, load generator, images and preflight steps |
| 3 | `install_deadman.sh` | checks the dead-man switch (servers end themselves after their deadline) |
| 3 | `bootstrap_loadgen.sh` | puts the harness on the load generator (the server that sends the writes) |
| 3 | `node_facts.sh` | records the hardware of each node (called by the bootstrap) |
| 3 | `ship_images.sh` | copies the locally built images to the servers |
| 3 | `deploy_obs.sh` | starts Prometheus and Grafana |
| 3 | `render_obs_config.sh` | writes the Prometheus config for the real nodes |
| 3 | `preflight.sh` | checks the live servers before a run |
| 3 | `inv.sh` | helper that other scripts load: reads the inventory, defines SSH |
| 4 | `step_test.py` | plans the speed ladders and computes `rates.json` |
| 4 | `gen_plan.py` | turns a matrix and rates into a plan |
| 5 | `aws/run_plan.sh` | checks, then starts a plan on the load generator |
| 5 | `disk_guard.sh` | refuses to start when a disk is nearly full |
| 5 | `campaign_watchdog.sh` | watches a running plan and alerts |
| 5 | `watch_once.sh` | one status look at a running plan |
| 5 | `g3.sh` | compares the harness with the native tools of etcd and Paxi |
| 5 | `g3.py` | prints that comparison |
| 5 | `aws/accept.py` | runs on the load generator: was it the limit of a run? |
| 6 | `collect.sh` | copies results, metrics and provenance into one dated folder |
| 6 | `verify.sh` | says if the servers can be destroyed |
| 6 | `audit/check_archive.sh` | computes the values of an archive again, with separate code ([audit/README.md](audit/README.md)) |
| 6 | `evidence.py` | per run: times, checks and Grafana pictures, from the archive |
| 6 | `aws/shots.sh` | pictures of finished runs while the servers live |
| 6 | `aws/capture.py` | takes those pictures (read only) |
| 7 | `aws/close_session.sh` | verifies the archives, destroys, proves that nothing is left |
| 7 | `zero_aws.sh` | checks that nothing on AWS still costs money |
| old | `deadman.sh`, `zero.sh` | Hetzner versions, not used on AWS |
