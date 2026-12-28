# Campaign Runbook — What Gets Spawned, For How Long, What It Costs, Where the Data Lives

Operational companion to `IMPLEMENTATION_PLAN.md` (M6) and
`DATA_ANALYSIS_METHODOLOGY.md`. This is the document a fresh session reads to
understand the *physical* campaign: topology, phases, durations, cost, storage,
and the Prometheus retrieval protocol. Authority order unchanged (live code >
plan+methodology > this file). Durations marked *pilot-refined* are finalized
by M6.2 before the campaign; treat them as budget-grade until then.

Created 2026-07-08. **Since D54 (25 Dec 2026) every cloud run is on AWS:** the
Terraform is `infra/aws/` with `infra/cloud-init.yaml` (tests: LOCAL_TESTING
§3). `infra/main.tf` (Hetzner) stays in the repo and is not used. The canary and
the pilot ran on AWS on 26 and 27 Dec 2026 (`docs/PILOT_CHANGES.md`), the
campaign on 27 Dec (`campaign/campaign-2026-12/`). To repeat them, follow
[REPLICATE.md](REPLICATE.md); this page has the background.

---

## 1. Topology — what `terraform apply` spawns

```
                        LAPTOP  (never in the measurement path)
     terraform apply/destroy · ssh admin (tunnels) · rsync results · git archive
          │ AWS API                                        ▲ results tree
          ▼                                                │ (rsync per phase)
┌─ AWS eu-north-1c ── 2 spread placement groups ── from outside: SSH, ping ─────┐
│                                                                               │
│              private network 10.0.0.0/24  ("thesis-net")                      │
│                                                                               │
│  consensus nodes (count & type are terraform variables)                       │
│  ┌───────────┐ ┌───────────┐ ┌───────────┐ ┌ ─ ─ ─ ─ ─┐ ┌ ─ ─ ─ ─ ─ ─ ─ ┐    │
│  │ node1 .11 │ │ node2 .12 │ │ node3 .13 │ │ node4 .14│ │ node5-7 .15-17│    │
│  │  docker:  │ │   (same)  │ │   (same)  │ │ CometBFT │ │ scaling cells │    │
│  │  SUT ctnr │ │           │ │           │ └ ─ ─ ─ ─ ─┘ └ ─ ─ ─ ─ ─ ─ ─ ┘    │
│  │  node_exp │ │           │ │           │   all m8id.large (1 core, 2 vCPU)  │
│  └─────▲─────┘ └─────▲─────┘ └─────▲─────┘   D21: one shape, 7 nodes          │
│        │ consensus writes    │ scrapes :9100 :2381 :7071 :7000 :26660         │
│        │ (open-loop)         │                                                │
│  ┌─────┴──────────────┐   ┌──┴──────────────────┐                             │
│  │ loadgen m8id.2xl.  │   │ obs .21  t3.medium  │                             │
│  │ .20: harness jar   │──▶│ prometheus + grafana│                             │
│  │ results tree (CSV) │◀──│ (query_range API)   │                             │
│  └────────────────────┘   └─────────────────────┘                             │
│    D11: fixed CPU for        scrape 5s, retention 15d,                        │
│    the instrument itself     snapshot API for archiving                       │
└───────────────────────────────────────────────────────────────────────────────┘
```

Resources per apply (the `infra/aws` defaults, D21 and D54): **30**. They are
9 servers (7 nodes, loadgen, obs), the network with its subnet, gateway and
routes, 1 security group, 2 spread placement groups (nodes 1 to 4; loadgen and obs; none for nodes 5 to 7, D58),
1 key pair, the dead-man schedules with their role, and 1 generated inventory
file. There are no Elastic IPs and no separate volumes: each root disk is
deleted with its server. After `terraform destroy`, `scripts/zero_aws.sh`
checks that no instance, volume, Elastic IP or schedule is left.

Disks: every server has a 40 GB network disk (gp3) as root. On the 7 nodes the
local NVMe disk is mounted on `/var/lib/docker`, `/var/lib/containerd` (Docker
29 keeps the containers' own files there, etcd's log included), `/root` and
`/var/tmp`, so the data of the systems and the fsync probe use the local disk. The loadgen and obs
keep their data on the network disk.

## 2. One shape (D21, D54) — one `infra/aws/main.tf`, its defaults

> `EXECUTION_AND_COST_MODEL.md` (2026-07-09) holds the older per-phase
> time/cost tables (phases A/B/C with 3, 7 and 4 nodes). D21 replaced the
> phases with one cloud shape; its serial-vs-parallel decision record still
> holds: **one system under test at a time** (serial blocks on shared
> infra), and destroy discipline is the only cost lever that matters.

**Before the apply** (laptop, free; the login lasts at most 12 h):

```bash
ssh-keygen -t ed25519 -C thesis -f ~/.ssh/aws_thesis -N ""   # once; the scripts use only this key
aws login --profile thesis          # browser; region eu-north-1
export AWS_PROFILE=thesis           # Terraform reads this login by itself
aws sts get-caller-identity
# m8id.large, m8id.2xlarge and t3.medium must all be offered in the chosen zone:
aws ec2 describe-instance-type-offerings --location-type availability-zone \
  --filters Name=instance-type,Values=m8id.large,m8id.2xlarge,t3.medium \
  --query 'InstanceTypeOfferings[].[Location,InstanceType]' --output text
( cd infra/aws && terraform init && \
  terraform plan -var expires_at=$(date -d '+12 hours' +%s) )     # Plan: 30 to add
```

No server and no script needs a cloud token. The login is needed only for
plan, apply, destroy and the zero check, not for the runs.

| Command (from `infra/aws/`) | Shape | USD/h |
|------------------------|-------|-----|
| `terraform apply -var expires_at=$(date -d '+12 hours' +%s)` (the author only, after G2) | 7 × m8id.large nodes + loadgen m8id.2xlarge (D60) + obs t3.medium | 1.654 |
| the same with `'+36 hours'` for the campaign (279 runs: 15.0 h of load plus 60 to 75 s per run = 20 to 21 h; at worst about 32 h, with 120 s per run and a quarter of the runs repeated); `'+42 hours'` when the E3 ladders also run in this session. With 12 h the nodes would end in the middle of the runs | the same | 1.654 |

The price is without VAT (2.051 with 24 % VAT), from the AWS price list for
Stockholm, Dec 2026: 7 × m8id.large 0.1386 + 1 × m8id.2xlarge 0.5544 + 1 × t3.medium 0.0432 + 9 public
IPv4 × 0.005 + 9 × 40 GB of gp3 at 0.0836 per GB-month. AWS bills per second
(60 s minimum). A session of 12 h costs 19.85 USD (24.61 with VAT). The
account has no spend limit (the advanced features, active since 25 Dec, remove
it), so AWS stops nothing by itself: the dead-man switch and `zero_aws.sh` are
the protection. A budget only sends an email, and its data is 8 to 12 h late.

`expires_at` (D25) has no default: whole epoch seconds, in the future, at most
72 h ahead. **The dead-man switch (D54) is in the first boot**, so it exists
before anybody logs in:
1. A timer on every server reads the server's own `expires` tag every 10 min
   and powers the server off after the deadline. Power-off deletes the server
   and its disks: the nodes at `expires`, the loadgen and obs 24 h later.
2. For a server that hangs, one EventBridge schedule per server terminates it
   15 min after its own deadline. The schedules run inside AWS.

**Run `scripts/install_deadman.sh deploy/inventory.env` first, right after the
apply.** It copies nothing: it checks the timer and a dry run on all 9 servers,
and must end with exit 0. **To extend a session**, apply again with a new
`expires_at` BEFORE the old deadline: the tags and the schedules change in
place, and no server is replaced. After the deadline the nodes are gone, and
the same command would create 7 new ones: do not apply then, collect from the
loadgen (it stays 24 h longer) and destroy.

**Prove the switch once, at the end of the canary** (about 25 min, about 0.50
USD; nothing else shows that it deletes a real server). After SAFE TO DESTROY:
stop layer 1 on node 1 (`on "$PUBLIC_NODE1" systemctl stop
thesis-deadman.timer`), then apply with `$(date -d '+3 minutes' +%s)` (0 to add,
0 to destroy). Nodes 2 to 7 must end by themselves within about 15 min
(layer 1) and node 1 at about 18 min (layer 2). Then destroy as usual.

**If an apply ends with an error**, some servers may run without the schedules
of point 2 and without an inventory file; only their own timer protects them.
Run the same apply again, or destroy at once and run `scripts/zero_aws.sh`.

**If the apply prints only `Still creating...` for more than 1 minute,** AWS
refuses servers and Terraform tries again without a message. Press Ctrl-C one
time and read the reason:
`aws cloudtrail lookup-events --region eu-north-1 --lookup-attributes AttributeKey=EventName,AttributeValue=RunInstances --max-results 5 --query 'Events[].CloudTrailEvent'`.
`InsufficientInstanceCapacity` means that the zone has too few free racks for
nodes 1 to 4 or too few servers: destroy, then use another zone (D58).

Another zone: only as `location = "eu-north-1b"` in
`infra/aws/terraform.tfvars`, before the first apply. Do not use `-var
location=`: one later command without it replaces all 9 servers.

A second apply does not replace a running server because of an edited
`cloud-init.yaml` or a new SSH key (`ignore_changes` in main.tf). A new
`location` replaces all servers, and a smaller node count deletes some: never
change them while results are on the VMs. Never apply with another SSH key on a
running cluster either: the servers keep the old key, but the inventory then
names the new one.

To roll out an edited `cloud-init.yaml`, destroy and apply. To keep the other
servers, add `-replace='aws_instance.vm["node1"]'` (this deletes that server's
disks). The new server has a new host key and no paxi image: on the
loadgen run `ssh-keygen -R <its private IP>`, then run `install_deadman.sh`,
`bootstrap_loadgen.sh`, `ship_images.sh`, `deploy_obs.sh` and `preflight.sh`
again. If a script on the laptop says `Host key verification failed`, delete
`deploy/inventory.known_hosts`.

Every cell runs on this shape: CFT cells use nodes 1–3, CometBFT nodes 1–4,
the scaling cells 5 or 7 (D21). The run lengths come from the plan (D22,
`gen_plan.py`), so the campaign's hours are known only after the pilot's
`r_max`. Within a block the run order is a seeded shuffle (methodology §1).

## 3. Anatomy of one run — why 8 minutes each *(pilot-refined)*

> **Superseded by D22 (the July design is kept below for its reasoning).**
> `gen_plan.py` writes the run lengths: a steady run is warmup 60 s +
> measure max(120 s, 15000 / rate); a leader_kill run is warmup 60 s,
> fault at 120 s, duration 240 s. The within-run CoV (`tp_cov` in
> `runs.csv`) is reported, not a gate; convergence is the gate.

```
standard run (baseline / rate sweep / non-failover faults):
  0:00  fresh SUT cluster start + health gate        ~1-2 min  (mutating cells: always fresh)
  0:02  warmup           180 s   discarded; JVM+page-cache settle (methodology §1)
  0:05  measurement      300 s   the only window that produces figures
  0:10  PrometheusExporter + ValidityChecker + CSVs  ~30 s
        ≈ 8 min measured + ~2 min overhead  →  ~10 min per run

failover trial (leader_kill, ≥30 trials — distribution is the object):
  0:00  fresh cluster + health gate                  ~1-2 min
  0:02  warmup           180 s
  0:05  measurement      180 s   fault injected at +60 s; ±60 s window captured
        ≈ 6 min measured + ~2 min overhead  →  ~8 min per trial
```

Why 300 s and not less: the within-run stability gate (CoV over the window)
and the convergence gate (warmup-tail vs measurement-head) both need enough
one-second buckets to be meaningful; 300 points is the floor the methodology
fixed. Why 180 s warmup: JVM systems (Kafka) warm slowly; the pilot's
convergence check demotes this from assumption to measurement.

Run-count budget behind the phase table (n=5 per cell, ≥30 failover trials):

| Block | Runs × minutes | Hours |
|-------|----------------|-------|
| Per CFT system: sat-search ~30m + sat 5×10m + sweep 15×10m + faults 20×10m + failover 30×8m | ~670 min | 11.2 |
| Phase A: 5 systems × 11.2 h | | ~56 |
| D7 conflict sweep (Paxos+EPaxos × c∈{2,10}%: re-search + sat + sweep) | 2×2×~220 min | ~15 |
| Phase B: 4 cells (2 systems × sizes {5,7}) × ~230 min baseline-only | | ~15 |
| Phase C: 2 BFT systems × 11.2 h | | ~22 |

## 4. Where results live

```
loadgen:~/<out>/<system>/<scenario>/size<N>[/c<NN>][/loss<NN>][/<durability>-<routing>]/<runId>/
    (<out>: the campaign-run --out, e.g. results; the optional segments only
     for a conflict run, a packet-loss run and a non-default variant)
    throughput.csv      per-second committed ops (harness)
    latency.csv         point percentiles + mean (harness)
    latency.hlog        FULL HdrHistogram, compressed — pooling input (P1.3)
    manifest.json       identity, window, params, digests, fault timestamp
    validity.json       ValidityChecker's 13 gates (methodology §4), each
                        PASS / FAIL / SKIP / NA with a reason (M5.5)
    metrics/*.csv       Prometheus query_range exports (M5.4) — see §5
```

Flow: written on **loadgen** during the run → `scripts/collect.sh
<inventory.env> <dest_root>` copies it to the laptop as a new
`<dest_root>/<UTC timestamp>/` (results with a `SHA256SUMS` built on the
loadgen, the Prometheus snapshot, provenance; it checks the sums and the
manifest count on both ends) → `scripts/verify.sh <archive>` prints SAFE
TO DESTROY or why not → the laptop copy is archived (offline copy).

`scripts/evidence.py <archive> ~/thesis-archives/evidence` then writes a
record of the runs: one line per run with its UTC times (start, end of the
warm-up, kill, end), its checks, and the folder of its raw metrics and logs,
plus two Grafana pictures of its time window. The pictures are taken on the
laptop from a copy of the archive's Prometheus snapshot, so no server is
touched. They illustrate; every number comes from `analyse.py`. Run it after
each collection: it takes only the pictures that are missing.

**Also collected
before destroy (EXECUTION_AND_COST_MODEL §6): per-block SUT container logs
and the docker-events audit (P4.5 — HotStuff's metrics ARE its logs) and the
campaign runner's own log.** The Prometheus TSDB
on obs is *secondary* (explanation layer): 15-day retention outlives the
campaign, and a TSDB **snapshot** (`--web.enable-admin-api` is already set)
is taken once at campaign end and archived beside the results tree. Nothing
on any VM is the sole copy of anything by the time `terraform destroy` runs.
The manifest's `environment` says where a run ran: `local` (`local-run`
on the laptop, P1.6), `compose` (the fake cloud) or `aws` (the real
cluster, D54), from the inventory's `ENVIRONMENT`. `analyse.py` admits only
`aws`; `--include-env ENV` admits another one for a functional check,
and then every figure says "NOT THESIS DATA (<env>)". Local and compose
runs are **never** thesis data.

## 5. Prometheus retrieval protocol — how each run gets *its own* metrics

The harness's `PrometheusExporter` (M5.4) makes every run self-contained.
Mechanics, in order:

1. **Time bounds come from the run's own manifest** — `started_at`/`ended_at`
   (ISO-8601 UTC, written by the harness on loadgen; chrony keeps all VM
   clocks within 5 ms, validity gate 6, so one clock domain is enough at a
   5 s scrape step).
2. **Pad the window by ±15 s** (3 scrape intervals) so boundary samples are
   not lost to scrape phase alignment.
3. For each line `<name> | <promql>` in `observability/export_queries.txt`:
   `GET http://obs:9090/api/v1/query_range?query=<promql>&start=<start-15s>&end=<end+15s>&step=5s`
   and write `metrics/<name>.csv` (`t_unix,t_iso,labels…,value` — one row per
   series sample).
4. **Selection is by `role` label, never by instance name.** Prometheus's
   `instance` label is `IP:port`; rev1 of the queries matched
   `instance=~".*LOADGEN.*"` which can never fire — the fix (2026-07-08) adds
   per-target `role: consensus|loadgen|obs` labels in `prometheus.yml`.
   Instance→node mapping in analysis uses `deploy/inventory.env`
   (10.0.0.11 → node1, …), which Terraform regenerates on every apply.
5. **Fail closed:** an empty result for any validity-relevant series is a
   validity FAILURE for that run, never a pass — an empty series means the
   retrieval path is broken, precisely when a gate must not wave runs through.
6. **Fault alignment:** the harness stamps the fault-injection time into the
   manifest (P1.4); gate 3 (fault ground truth) then checks the PER-SYSTEM
   witness (`etcd_leader_chg` / `cmt_rounds` or `cmt_missing_vals` (F-S5) /
   `kafka_urp`: a rise above its last sample before the mark; `node_up` is
   not a witness, D47) in [mark, mark + 60 s] (F-S8: a move before the mark does not
   count); paxi/hotstuff
   have no server metrics and SKIP loudly until the P4.5 docker-events
   audit (methodology §4.3, F41).
7. **Clock evidence (F-S6, D35), part of gate 6 since the canary of 26 Dec 2026:**
   gate 6 needs `clock_sync` (`node_timex_sync_status`) = 1 in every sample and
   `clock_est_error` (chrony's estimate) below 5 ms, beside `clock_offset`. The
   offset alone is no evidence on a VM: chrony zeroes it at its start and steers
   by frequency (chrony 4.5, `sys_timex.c`), and an unsynchronised kernel reads 0
   too (fake cloud, 2026-12-17). The canary: 1 in all 3186 samples of the 9 VMs,
   estimate at most 0.023 ms. To read the values of a tree:
   `find results -name clock_sync.csv -exec awk -F, 'FNR>1 && $NF!=1' {} +` prints
   nothing; `chronyc tracking` of every VM is in the archive's
   `provenance/host_state.txt`. On AWS chrony follows Amazon Time Sync
   (169.254.169.123).

Worked example — leader-change corroboration for a leader_kill run:

```
GET /api/v1/query_range
    ?query=etcd_server_leader_changes_seen_total
    &start=2026-08-03T14:02:45Z   (manifest started_at − 15 s)
    &end=2026-08-03T14:11:15Z     (manifest ended_at + 15 s)
    &step=5s
→ metrics/etcd_leader_chg.csv ; gate 3 asserts the counter increments
  in [fault_injected_at, + 60 s], else the run is reclassified.
```

## 6. Config management decision — Terraform + cloud-init, **no Ansible**

Recorded decision (2026-07-08): Ansible is not used. The three layers are
already owned: **Terraform** owns infrastructure state (create/destroy,
inventory generation); **cloud-init** owns first-boot node substrate (docker,
node_exporter, chrony, stress-ng — idempotent by construction, runs once);
the **harness's RemoteSshProvider** owns everything dynamic (per-system
container lifecycles, fault injection), in typed Java behind golden tests
(G2). Ansible would add a third automation language and a second idempotency
model to do ~40 lines of glue — and would put YAML-templated orchestration in
exactly the layer where v6 died. If a future need appears (e.g., rotating a
package on live VMs mid-campaign), the answer is destroy/re-apply, not
mutation — the whole design is built around disposable, reproducible VMs.

## 7. Standing safety rules

- `terraform destroy -var expires_at=$(date -d '+12 hours' +%s)` after
  every session (`expires_at` has no default, so destroy needs it too; a
  plan without it stops at "The root module input variable "expires_at" is
  not set"), from `infra/aws/`, with the same `location` as the apply; then
  `scripts/zero_aws.sh`, which must print "ZERO: no instances, no volumes, no
  Elastic IPs, no schedules"; then `aws logout --profile thesis`. Billing is
  only provably stopped by absence of servers. Log in again first if the
  login is older than 12 h.
- There is no cloud token: `aws login` keeps a temporary login on the laptop,
  and no server holds a credential of the account. Never commit `*.tfvars`,
  the state or the inventory (.gitignore already blocks them).
- No `terraform apply` before Gate G2 (golden tests human-reviewed + canary
  P3.4 green). Local `validate`/`plan` are always allowed — they bill nothing.
- Results are collected (`collect.sh`: checksums and manifest count) and
  `verify.sh` says SAFE TO DESTROY on the laptop **before** destroy.

## 8. Pilot plans — canary, step test (`r_max`, `rates.json`), baselines (PLAN 5.3, 5.5; D22)

`scripts/step_test.py` writes the step plan and reads its results.
`campaign-run --plan` runs its rows (`exp` = `STEP`) as ladders, with three
rules that differ from campaign rows (`StepLadder.java`):

- **No retry.** A step runs once. A step that fails above saturation is
  data, not an accident. A resume never reruns a step that finished (its
  manifest exists, or `journal.jsonl` shows that its attempt threw).
- **Early stop.** A ladder stops after 2 CONSECUTIVE steps that do not
  qualify (the D22 rule below; a step that threw does not qualify). Two,
  not one: one transient stall must not end a ladder. The other ladders
  run on.
- **Ledger.** Each step skipped by a stop gets one line in
  `<out>/skipped.tsv` (`run_id`, `stopped_after` = the two run_ids,
  `reason`) and a journal line `skipped`. `verify.sh` counts these rows as
  skipped by design, not as missing. A resume after a loadgen kill reads
  the ledger, the journal and the manifests again: it reruns only the step
  that did not finish and makes the same stop decision.

- **`plan`**: one ladder per (system, size) of `campaign/matrix.yaml`, in
  matrix order: start × 1.25^k, 14 steps. Starts: etcd 1000, Paxos and
  EPaxos 500, CometBFT 100 ops/s; tops 18190, 9095 and 1819 ops/s. The
  starts are low guesses, not predictions; `--start SYSTEM=RATE`,
  `--factor`, `--steps` and `--only SYSTEM:SIZE` change them, and
  `--ladder SYSTEM=R1,R2,...` gives exact steps. With the early
  stop the steps above `r_max` + 2 never run, so a long ladder costs nothing
  when it saturates. One ladder is one block. Every step is a
  campaign-length steady run (D22: warmup 60 s, measure max(120 s,
  15000/rate)). Window = ⌈rate × 6 s⌉ (F7), so the window never limits a
  step; CometBFT is capped at 899 in flight per node (T12).
- **`rates`**: a step qualifies when its manifest says `complete`, it has
  0 errors in the status window [warmup, end) (the manifest's `errors` less
  those that completed in a warmup second, from `outcomes.csv`; without
  `outcomes.csv` the whole-run count), `omitted_by_schedule` = 0, and the
  mean committed ops/s over [warmup, duration) is ≥ 95 % of `rate_ops_s`,
  and the step meets `rate_adherence`'s two conditions (D49: ≥ 99 % of the
  planned ops committed within 5 s of their planned send time, backlog
  growth ≤ 1 %). A step without `due_committed` in `outcomes.csv` does not
  qualify.
  `r_max` = the highest qualifying step. `window` = ⌈2 × `r_max` [ops/s] ×
  p99 [s]⌉, in ops in flight, where p99 is the largest `latency.csv` p99
  (µs) over every run of every qualifying step (all ≤ `r_max`; a dip never
  counts); `rates.json` keeps it as `p99_us` and its step as `p99_step`. It
  writes nothing and exits 2 when a pair has no qualifying step, when the
  top step qualified (the ladder never saturated, so `r_max` is only a
  lower bound), when the step above `r_max` has no run, or when a step lacks
  only `due_committed` (a harness before D46: run the step test again). A failed step
  below `r_max` (a dip) is a warning only. The rule is the same in Java (the
  runner's stop) and Python (`rates`): both test it on the same cases,
  `harness/src/test/resources/step-qualification/`. `rates` also checks
  `skipped.tsv` against its own judgement and against the ladder (the two
  stopping steps are the two directly below the first skipped step, and
  every step above it is listed).
- **Before gen_plan**, read `p99_step` in `rates.json`: one outlier p99 at
  an early step (JIT, a leader election) sets the window, and for CometBFT
  it can trip gen_plan's T12 refusal (⌈window / live nodes⌉ ≥ 900;
  leader_kill rows have n − 1 live nodes). Never edit `rates.json`. A rerun
  of that step does not lower the window: `rates` keeps the largest p99 of
  every run of a qualifying step in all the trees it is given. If T12
  trips, stop and record it as an open issue (no tool path lowers it yet).

**Commands** (laptop, repo root, after `preflight.sh` passes). Four plans,
each with its own `--out` (one tree holds one plan): the canary (PLAN 5.3,
before any `r_max`), the four E1 ladders, then the step-5 baselines (they
need only the E1 `r_max`), then the three E3 ladders, only if they still fit
before `expires_at` (else at the start of the campaign session).

```bash
launch() {  # launch [-i inventory.env] <plan.tsv> <out> [rates.json]: campaign-run on the loadgen, detached.
            # -i: the laptop's inventory, default deploy/inventory.env (fake cloud:
            # -i deploy/inventory.compose.env). The plan and rates.json may be any path;
            # the plan goes to /root/<its file name>. (--inventory below is the loadgen's own.)
            # A campaign plan's rates.json goes into <out> first: the archive carries it.
            # `;` not `&&` after cd: `cd && nohup ... &` backgrounds a subshell that keeps
            # the SSH session open until the plan ends (fake cloud, 4.1). `>>`: a relaunch
            # keeps the killed part's log; each launch first writes a line "== launch <UTC>".
            # <out> is a name under /root: not absolute, no trailing slash (B-R7 N4).
  local OPTIND=1 opt inv=deploy/inventory.env plan rates=""
  while getopts i: opt; do [ "$opt" = i ] && inv=$OPTARG || return 1; done; shift $((OPTIND - 1))
  [ $# -ge 2 ] || { echo "usage: launch [-i inventory.env] <plan.tsv> <out> [rates.json]" >&2; return 1; }
  case $2 in /*|*/) echo "launch: <out> $2 must be a name under /root (not absolute, no trailing /), nothing started" >&2; return 1 ;; esac
  plan=$(realpath -e "$1") || { echo "launch: $1 does not exist, nothing started" >&2; return 1; }
  [ -z "${3:-}" ] || rates=$(realpath -e "$3") || { echo "launch: $3 does not exist, nothing started" >&2; return 1; }
  ( . scripts/inv.sh "$inv"
    # One campaign-run at a time (B-R7 M2; campaign-run also locks <out>/.lock itself,
    # and every harness command locks its cluster: <inventory>.lock, D47).
    # `^java`: the remote shell's own command line also names the jar.
    alive=$(on "$PUBLIC_LOADGEN" "pgrep -af '^java -jar consensus-bench.jar (campaign|remote|oracle)-run' || true") \
      || { echo "launch: cannot reach the loadgen, nothing started" >&2; exit 1; }
    [ -z "$alive" ] || { printf 'launch: a harness process is still alive on the loadgen, nothing started:\n%s\n' "$alive" >&2; exit 1; }
    put "$plan" "$PUBLIC_LOADGEN:/root/${plan##*/}" \
      || { echo "launch: $plan not on the loadgen, not started" >&2; exit 1; }
    [ -z "$rates" ] || { on "$PUBLIC_LOADGEN" "mkdir -p /root/$2" && put "$rates" "$PUBLIC_LOADGEN:/root/$2/rates.json"; } \
      || { echo "launch: $rates not on the loadgen, ${plan##*/} not started" >&2; exit 1; }
    on "$PUBLIC_LOADGEN" "cd /root || exit 1; echo '== launch $(date -u +%FT%TZ)' >> $2.log; \
        nohup java -jar consensus-bench.jar campaign-run \
        --plan ${plan##*/} --inventory deploy/inventory.env --out $2 >> $2.log 2>&1 < /dev/null &" )
}
# Each plan is done when /root/<out>.log on the loadgen has a line "plan done" AFTER its
# last "== launch" line (a relaunch, e.g. after an ABORTED plan, keeps the old "plan done"
# line above the new marker; B-R7 L2). rc 0 = done and not aborted:
#   on "$PUBLIC_LOADGEN" "awk '/^== launch /{d=0} /plan done/{d=1} /plan done.*ABORTED/{d=0} END{exit 1-d}' /root/<out>.log"
# Loadgen JVM killed or rebooted mid-plan: run the same launch again. Rows with a
# complete manifest and a validity.json are skipped (resume; a STEP row is never
# rerun: see "NOT SAFE for a step" below); the killed row's partial directory
# moves to /root/failed-attempts/<out>/ and the row runs again, at most 2 attempts in all
# (a row that already had 2 is skipped: "retry budget spent"). Rehearsed in PLAN 4.1.
# The plan stops with "journal.jsonl in <out> is unreadable" (a write cut inside a
# character): keep the file, drop only its bad bytes, then launch again. Every whole
# line stays, so every attempt still counts (iconv exits 1 and names the cut):
#   cd /root/<out> && mv journal.jsonl journal.jsonl.unreadable \
#     && iconv -f UTF-8 -t UTF-8 -c journal.jsonl.unreadable > journal.jsonl
# Watch it meanwhile: REMOTE_RESULTS=<out> scripts/campaign_watchdog.sh deploy/inventory.env
# (alerts only; it also runs collect.sh after each block when COLLECT_DEST=<dest_root> is set)

# 0. The canary (PLAN 5.3, after the B2 checks): 1 baseline per system, 1 leader_kill per
#    system with a leader, at the fixed stand-in rates of campaign/canary-rates.json.
scripts/gen_plan.py --matrix campaign/canary.yaml --rates campaign/canary-rates.json \
    --seed <N> --out canary.tsv --inventory deploy/inventory.env
#   7 runs in 1 blocks
scripts/preflight.sh deploy/inventory.env canary.tsv
#   on AWS: 66 passed (without a plan: 65 passed, 1 skipped). One check per node is that
#   docker, containerd, /root and /var/tmp are on the local NVMe disk (D54), and one that
#   the clock follows the Amazon time source
scripts/disk_guard.sh deploy/inventory.env \
  && launch canary.tsv canary
REMOTE_RESULTS=canary scripts/collect.sh deploy/inventory.env ~/thesis-archives/canary
C=~/thesis-archives/canary/<UTC>
#   AWS network limits (D54): collect.sh writes them to provenance/host_state.txt; every
#   counter must be 0. By hand, before any destroy:
#     ethtool -S <interface> | grep exceeded
scripts/verify.sh $C                          # SAFE
scripts/step_test.py readout $C/results       # each run kept, or EXCLUDED with its FAIL gates
#   CometBFT rate gate (D46): the share on schedule and the growth of the backlog per run
find $C/results -path '*tendermint*' -name validity.json -exec \
  jq -r '.gates[] | select(.gate == "rate_adherence") | "\(.state) \(input_filename): \(.detail)"' {} +
#   PLAN 5.3 passes when every FAIL (and every SKIP in validity.json) has a named reason;
#   then the clock_sync canary check of §5 (F-S6).
#   Paxos leader_kill row: the two survivors log EOF in a loop until teardown (F26), so
#   its log collection is slow (6-8 min on the fake cloud) and a docker log can rotate.
#   Check that its logs/ holds thesis-paxi1, 2 and 3 .log.gz (paxi1's is empty, 20 bytes:
#   Paxi logs nothing before the kill). The harness stops a dump at 295 s
#   (LOG_DUMP_DEADLINE less 5 s; the slowest on the fake cloud took 274-295 s). That loses
#   the file, not the run, and verify.sh does not report it. The only trace is on the
#   loadgen, and collect.sh does not copy it, so look before any destroy:
#     on "$PUBLIC_LOADGEN" "grep 'could not collect logs of' /root/canary.log"

# 0b. G3 (PLAN 5.4, after the canary): the harness against etcd's benchmark and Paxi's
#     client benchmark (the oracles image), etcd n=3 and Paxos n=3, at 225 ops/s (the
#     canary's baseline rate), 60 s warmup + 120 s measured, window 1200. Four cluster
#     formations, one after the other (see "G3" below the code).
scripts/g3.sh deploy/inventory.env ~/thesis-archives/g3
#   Prints harness/native for throughput and median latency and writes g3.tsv into
#   ~/thesis-archives/g3/<UTC>/ (with both tools' output and the harness runs).
#   Exit 0: every ratio within 15 %; 1: a ratio outside it, or a median NOT COMPARABLE:
#   explain it in the ledger; 2: an input is missing, or a harness run is not complete
#   or not valid (validity.json); 3: a run failed (read its log there).
#   The author confirmed the band of 15 % on 22 Dec 2026.
# Before step 1: no native tool may be left on the loadgen. A stray etcd benchmark
# redials the next cluster on the same IPs and loads the E1 steps (review B-R8 M1).
# This must print nothing:
( . scripts/inv.sh deploy/inventory.env
  on "$PUBLIC_LOADGEN" "docker ps -a --format '{{.Names}} {{.Image}}' | grep -E 'thesis-g3-native|oracles' || true" )

# 1. The E1 ladders: etcd n=3, Paxos n=3, EPaxos n=3, CometBFT n=4.
scripts/step_test.py plan --only etcd:3 --only paxos:3 --only epaxos:3 --only tendermint:4 \
    --out step-plan-e1.tsv
#   56 runs in 4 ladders; at most ~3.7 h, ~2.1 h if r_max is step 6 of 14
scripts/preflight.sh deploy/inventory.env step-plan-e1.tsv     # includes the dry run
scripts/disk_guard.sh deploy/inventory.env \
  && launch step-plan-e1.tsv pilot-step
REMOTE_RESULTS=pilot-step scripts/collect.sh deploy/inventory.env ~/thesis-archives/pilot-step
E1=~/thesis-archives/pilot-step/<UTC>
scripts/verify.sh $E1                         # SAFE (a step that threw: see below)
scripts/step_test.py rates $E1/results --matrix campaign/pilot-baselines.yaml \
    --out $E1/rates-e1.json                   # checks exactly the four E1 pairs

# 2. The step-5 baselines: 2 per system at 75 % of r_max + 1 Paxos leader_kill (N1).
scripts/gen_plan.py --matrix campaign/pilot-baselines.yaml --rates $E1/rates-e1.json \
    --seed <N> --out pilot-baselines.tsv --inventory deploy/inventory.env
#   9 runs in 2 blocks; <N> is any integer, written into every row
scripts/preflight.sh deploy/inventory.env pilot-baselines.tsv
scripts/disk_guard.sh deploy/inventory.env \
  && launch pilot-baselines.tsv pilot-baselines $E1/rates-e1.json   # verify.sh needs it (E1/E5 rows)
REMOTE_RESULTS=pilot-baselines scripts/collect.sh deploy/inventory.env ~/thesis-archives/pilot-baselines
B=~/thesis-archives/pilot-baselines/<UTC>
scripts/verify.sh $B
scripts/step_test.py readout $B/results       # PROVISIONAL gate values, warmup drift, N1 (below)

# 3. The E3 ladders: etcd n=5, n=7, CometBFT n=7. Their worst case (all 42
#    steps) from the E1 steps' measured wall time, plus 0.5 h:
jq -s '[.[] | select(.outcome != "skipped" and .outcome != "started") | .duration_s] | add / length * 42 / 3600 + 0.5' \
    $E1/results/journal.jsonl                 # hours; start only if now + this < expires_at
scripts/step_test.py plan --only etcd:5 --only etcd:7 --only tendermint:7 --out step-plan-e3.tsv
#   42 runs in 3 ladders; at most ~2.8 h, ~1.6 h if r_max is step 6 of 14
scripts/preflight.sh deploy/inventory.env step-plan-e3.tsv
scripts/disk_guard.sh deploy/inventory.env \
  && launch step-plan-e3.tsv pilot-step-e3
REMOTE_RESULTS=pilot-step-e3 scripts/collect.sh deploy/inventory.env ~/thesis-archives/pilot-step-e3
E3=~/thesis-archives/pilot-step-e3/<UTC>
scripts/verify.sh $E3
# The campaign's rates.json (PLAN 6.1), from both step trees:
scripts/step_test.py rates $E1/results $E3/results --out rates.json
```

**G3** (`scripts/g3.sh`, read-out `scripts/g3.py report <dir>`). Per
system it runs `remote-run` (open loop) and then `oracle-run`: the same
provider recipe starts a fresh cluster on the same VMs (the harness has no
mode that keeps a cluster up), runs the native tool on the loadgen, and
stops the cluster. On a timeout, oracle-run kills the command's whole
process group. The tool's container is not in that group, so g3.sh names it
`thesis-g3-native` and removes it before and after every oracle-run. Each
native tool runs a discarded warmup pass, then a measured pass, at the same
rate, with as many clients as the harness's window. The tools: etcd
`benchmark put --rate --precise` (v3.4.30), one connection per node; Paxi's
client benchmark (6823d0b), writes only, to node 1, as the harness's Paxos
driver. Values: 1024 B for etcd on both sides; 10 B
for Paxos on both sides, because Paxi's client always writes a 10-byte
value (so the harness's Paxos run uses `--valsize 10`). Both tools are
rate-limited **closed** loops: a client waits for its reply, and a request
is timed from its actual send. So a native median is compared only when
both sides achieved ≥ 95 % of the rate; else the row says NOT COMPARABLE.
The band: within 15 % (IMPLEMENTATION_PLAN M6.1),
with 0.8–1.25× (PLAN 5.4, PROJECT_STATE 4.2) printed beside it. A harness
run that is not valid (its validity.json) gives no comparison (exit 2);
its errors, if any, are named on its rows. What G3 cannot show: below
capacity the throughput ratio is about 1 by construction, so the verdict
rests on the medians; there is one run per side, harness first; and the
harness median includes its own wake lag (the park overshoot, measured
18 Dec: p50 about 80 µs, a few % above 240 µs; `WorkloadEngine.java`).
Under each median the read-out prints the run's own send delay and its median
from the real send (D59), for the explanation only: they change no verdict. Kafka has
no G3 run (D19: the campaign measures etcd, Paxos, EPaxos and CometBFT). The G3 folder is not a
campaign tree: never give it to `verify.sh` or `analyse.py`, and never
copy its runs into a results tree (they say `environment` = aws).

`rates` prints one line per step (achieved, errors, unsent, p99, window,
verdict) and one line per pair with `r_max`, p99 and `window`. Use the final
`rates.json` for `gen_plan.py --rates` (PLAN 6.1). If the E3 ladders move to
the campaign session, run step 3 there first, and build `rates.json` from
the E1 archive and the new E3 archive before `gen_plan.py`.

**The campaign launch** (PLAN 6.1–6.3), with the same `launch`. Its third
argument puts `rates.json` into `<out>`, so `collect.sh` archives it as
`results/rates.json`, inside the `SHA256SUMS` built on the loadgen, and
`verify.sh` refuses a campaign archive (a plan row with exp E1–E5) without
it, or without an `r_max` for each (system, size) of the plan.

```bash
scripts/gen_plan.py --matrix campaign/matrix.yaml --rates rates.json --seed <logged> \
    --out plan.tsv --inventory deploy/inventory.env
scripts/preflight.sh deploy/inventory.env plan.tsv
scripts/disk_guard.sh deploy/inventory.env \
  && launch plan.tsv results rates.json
# in a second terminal, while the plan runs. COLLECT_DEST copies after each block, WHILE the next
# run is measured: seven runs of our campaign overlapped a copy (DIARY.md, event 6). Leave it out,
# as we did for blocks 7 and 8, and collect once at the end:
REMOTE_RESULTS=results COLLECT_DEST=~/thesis-archives/campaign \
    scripts/campaign_watchdog.sh deploy/inventory.env
# when the plan is done, the final collect:
scripts/collect.sh deploy/inventory.env ~/thesis-archives/campaign
A=~/thesis-archives/campaign/<UTC>
scripts/verify.sh $A                                   # SAFE, rates.json included
python3 analysis/analyse.py $A/results --rates $A/results/rates.json --out <dir>
```

**The threshold read-out** (`readout`, PLAN 5.5 step 5). Per baseline run:
kept (status `complete` and `validity.json` valid) or EXCLUDED with the
failed gates, and its value for each PROVISIONAL gate:
`non_committed_rate` (`baseline_error_rate`), peak window occupancy =
max of `metrics/harness_inflight.csv` after the warmup / `window`
(`window_headroom`), and
|head − tail| / tail of throughput over the last 60 s of warmup and the
first 60 s of measurement (`convergence`). Also, for PLAN 5.5 step 4 (run
length; reported, not a gate): `warmup_latency_drift` = |`p50_measure_first30_us`
− `p50_warmup_last30_us`| / `p50_measure_first30_us`, the median latency of the
first 30 s of measurement against the last 30 s of warmup (manifest fields,
committed and timed-out ops by intended send time). Per system: the worst value over
its kept runs, then the thresholds in force, then the step-4 rule: a drift
above 0.10 in any kept baseline means the 60 s warmup is too short;
lengthen it (D22) before the campaign. The author sets each
threshold from these values (a decision, recorded with its number); a
change to a constant in `ValidityChecker` is a code change, test-first,
before the campaign. **N1:** the Paxos leader_kill line must say `kept`
(the F26 wedge is preregistered E5 data: `error_rate` high, commits after
the mark 0). If it says EXCLUDED, stop and decide before the campaign.

**When `verify.sh` says NOT SAFE for a step.** A step that threw (its
journal line says `failed`) has no run directory with all files, and neither has
a step whose loadgen was killed after its manifest but before
`validity.json` or `logs/`. The runner never reruns either, by design. Add
one line per such step to `<archive>/accepted-missing.txt`, for example
`<run_id> step threw (journal.jsonl): never rerun by design`, then run
`verify.sh` again.

**When `verify.sh` says NOT SAFE for any other row.** The FAIL line is
followed by the row's last journal line. `skipped: retry budget spent
(resume): 2 attempts` means the row had both its attempts (the first and
one retry, counted across relaunches) and the runner never runs it again,
by design. The `plan done` line counts such a row under "skipped (resume)",
so it does not read as a failure there; `analyse.py` lists it in
`excluded.csv` ("no run directory", "no manifest.json", or "no
validity.json" for a row cut while it collected its evidence). Never rerun it
into a new `--out` to fill the gap: a new tree starts the budget from 0,
which escapes the rule. Accept it as missing with its cause, for example
`<run_id> retry budget spent (journal.jsonl): 2 attempts, never rerun by design`,
then run `verify.sh` again. A systemic outage (the breaker stopped the plan,
or a cluster never formed) uses up an attempt of each row that failed, even
when no measurement started. That is correct for bias. Accept those rows the
same way and name the outage as the cause; a rerun of them in a new tree
needs a recorded decision by the author first. The breaker
(`MatrixRunner.breakerReason`) stops a plan after 3 consecutive failed
attempts, or when more than 25 % of at least 8 attempts failed (retries
included). Only a thrown exception counts as failed, not a run whose
manifest says `status: failed`; `campaign-run` then exits 2 and
`heartbeat.json` carries the `abort_reason`. An unreadable `journal.jsonl`
or step-ladder state stops the plan the same way. `cells_done` leaves out
rows whose retry is pending, so after an abort it can be lower than the
number of rows tried.

**Run count and cloud time** (default plan: 7 ladders of 14 steps, each
step 180 s, CometBFT's first step 210 s; overhead per run 60 s, from the
fake cloud: start/teardown ≈ 25 s + post-run export ≈ 21 s, review-B-S
check 5; and 120 s, the runbook's ~2 min). With the early stop a ladder
costs `min(k + 2, 14)` steps when `r_max` is step `k`:

| `r_max` at step | 4 | 5 | 6 | 7 | 8 | 10 | 12–14 (no stop) |
|---|---|---|---|---|---|---|---|
| Runs, 7 ladders | 42 | 49 | 56 | 63 | 70 | 84 | 98 |
| Hours at 60 s | 2.8 | 3.3 | **3.8** | 4.2 | 4.7 | 5.6 | 6.5 |
| Hours at 120 s | 3.5 | 4.1 | 4.7 | 5.3 | 5.9 | 7.0 | 8.2 |
| of which E1 (4 ladders), 60 s / 120 s | 1.6 / 2.0 | 1.9 / 2.3 | 2.1 / 2.7 | 2.4 / 3.0 | 2.7 / 3.3 | 3.2 / 4.0 | 3.7 / 4.7 |
| of which E3 (3 ladders), 60 s / 120 s | 1.2 / 1.5 | 1.4 / 1.8 | 1.6 / 2.0 | 1.8 / 2.3 | 2.0 / 2.5 | 2.4 / 3.0 | 2.8 / 3.5 |

A ladder whose top step qualifies (etcd above 18190, Paxi above 9095,
CometBFT above 1819 ops/s) needs an extension (below): 2–4 steps, ≈ 8–20
min, plus ≈ 0.3 h for its collect, verify, `rates` and relaunch. With 10
steps and the old retry, the plan took ≈ 98 runs (≈ 6.5 h), up to 140
(≈ 9.4 h), and a ladder above the old tops (etcd 7451, Paxi 3725, CometBFT
745) always needed an extension.

**Pilot session budget** (PLAN 5.2: the nodes expire at `expires_at` = now
+ 12 h; the dead-man deletes the loadgen and obs only 24 h later, so
collect and verify still work after the nodes are gone). The stages:

| Stage | Runs | Hours | Source |
|---|---|---|---|
| 5.2 apply, dead-man switch, bootstrap (with node_facts), images, obs, preflight | — | 0.5–1 | bootstrap_loadgen took 7 min 35 s on the fake cloud; the rest is an estimate |
| 5.3 canary: B2 checks, then `campaign/canary.yaml` | 7 | 1–1.5 | 7 runs ≈ 0.6–0.75 h (1520 s of run shapes + 60–120 s overhead each + the Paxos leader_kill verdict, 129 s on the fake cloud); the manual checks are an estimate |
| 5.4 G3 at one rate (`scripts/g3.sh`) | 4 (2 harness, 2 native) | ≈ 0.5 | 13 min on the fake cloud (18 Dec: 4 × 180 s of load plus 4 formations); the overhead on AWS is an estimate |
| 5.5 step test (this section) | 42–98 | 2.8–8.2 | table above |
| collect and verify the E1 tree, `rates`, the baseline plan | — | ≈ 0.3 | estimate |
| 5.5 step 5: `pilot-baselines.yaml` | 9 | 0.65–0.8 | 8 × (180 s + 60–120 s) + 1 leader_kill (240 s + overhead + ≈ 129 s verdict) |
| 5.6 collect, verify, destroy, `zero_aws.sh` | — | ≈ 0.5 | after the nodes' work; outside the 12 h |

The whole session while the nodes are needed, all 7 ladders in one go:

| Case | Step test | Nodes needed |
|---|---|---|
| Nominal: `r_max` at step 6, 60 s, the middle of each estimate | 3.8 h | ≈ 7.2 h |
| Late saturation: step 10, 120 s, the high estimates | 7.0 h | ≈ 11.1 h |
| No stop in any ladder, 60 s, high | 6.5 h | ≈ 10.5 h |
| No stop, 120 s, high | 8.2 h | **≈ 12.3 h: over** |
| No stop and every ladder extended, 120 s, high | 10.8 h | **≈ 14.9 h: over** |

So the session does not fit in its worst cases if the 7 ladders run as one
plan. With the launch above, the pilot's must-haves (5.2–5.4, the E1
ladders, the E1 collect and `rates`, the 9 baseline runs) need ≈ 5.6 h
nominal and at most ≈ 8.8 h (E1 with no stop at 120 s, high estimates),
≈ 10.4 h if all four E1 ladders also need an extension. The E3 plan then
needs 1.6 h nominal, at most 2.8–3.5 h: start it only if the `jq` estimate
of step 3 (its worst case from the measured wall time, plus 0.5 h) fits
before `expires_at`. Else, in this order:
1. Run the E3 ladders at the start of the campaign session (`+42 hours`, §2), with their own
   `--out`, before `gen_plan.py --rates` (it needs their `r_max`).
2. The author extends the session: `terraform apply` again in `infra/aws/`
   with a new `expires_at` (at most 72 h ahead) and the same `location`. No
   server is replaced. This is an apply, the author's action.
Do not kill a running plan to save time: `verify.sh` would call its unrun
rows missing. 5.5 step 3 (CometBFT client switch, TDD and a golden
re-sign) does not fit in this session. If it is needed, it is a second
pilot session.

**When `rates` refuses:**
- *Never saturated*: run the extension command that it prints. It gives
  the original ladder's next 4 steps exactly (`--ladder`), and its
  `--warmup` and (if that plan set one) `--measure`, read from its
  `plan.tsv`, so the new steps have the same shape, for example
  `scripts/step_test.py plan --only etcd:3 --ladder
  etcd=22737,28422,35527,44409 --warmup 60 --inventory
  deploy/inventory.env --out step-plan-etcd-n3-ext.tsv`. Do not rebuild it
  with `--start`: a ladder restarted at a middle step can be 1 op/s off
  the original (18190 × 1.25 gives 22738). Launch that plan
  with `--out pilot-step2`. One tree holds one plan, so the extension needs
  its own `--out`. Collect it, then give both trees:
  `step_test.py rates <archive1>/results <archive2>/results --out rates.json`.
- *No qualifying step* (the ladder stopped after its first two steps):
  first read those two steps in `journal.jsonl` and their manifests
  (`first_cause_*`). If the first one has no run (its attempt threw), plan
  the same ladder again. Else plan only steps below the old first rate, as
  an exact list of 2 or more: divide by 1.25 again and again, and round.
  For a CometBFT ladder that began at 100: `scripts/step_test.py plan
  --only tendermint:4 --ladder tendermint=41,51,64,80 --inventory
  deploy/inventory.env --out step-plan-tendermint-n4-low.tsv` (etcd from
  1000: `410,512,640,800`; Paxos and EPaxos from 500: `205,256,320,400`),
  with the old plan's `--warmup` and `--measure` if it set them. Launch it
  with a new `--out`, collect it, and give every tree to `rates` (the other
  pairs are only in the first one). The old first rate, which failed, is
  then the step above the new ones, so `next_rate` is a full ladder step
  above `r_max`, as the D38 one-step rule needs. `r_max` stays below the
  old first rate: a failed step counts even if a later run of it qualifies.
  If no new step qualifies, plan lower again in the same way.
  Do not use a lower `--start`: its steps fall between the old ones. Fake
  cloud, 19 Dec: `--start tendermint=50` gave `r_max` 122 and `next_rate`
  125 (from the old ladder), only 2.5 % apart. `rates` can also refuse,
  when the step above `r_max` is one that the old ladder skipped.
- *No run at the step above `r_max`* (its attempt threw): the runner never
  reruns a step in its `--out`. Run the command that `rates` prints
  (`--ladder S=<that step>,<the next step>`, the original ladder's steps,
  with its warmup and measure), launch it with a new `--out`, collect it,
  and give both trees.
- *A `skipped.tsv` line disagrees*: the Java and the Python rule differ
  on real data. Stop and fix the rule (both sides test the shared cases)
  before you use any `r_max`.
- *Dip warning*: `r_max` stays the highest qualifying step (D22). Read the
  dip step's manifest (`first_cause_*`) before you accept it.

**Dress rehearsal on Compose (PLAN 4.1)**: four ladders, short steps
(compose only: the D22 N floor does not apply):

```bash
scripts/step_test.py plan --only etcd:3 --only paxos:3 --only epaxos:3 --only tendermint:4 \
    --start etcd=50 --start paxos=50 --start epaxos=50 --start tendermint=25 \
    --factor 2 --steps 5 --warmup 10 --measure 90 \
    --inventory deploy/inventory.compose.env --out step-plan-compose.tsv
#   20 runs in 4 ladders; at most ~0.9 h (30 s of measurement is too short for CometBFT's blocks, D49)
```

Run it as above with `deploy/inventory.compose.env`, then
`step_test.py rates <archive>/results --environment compose --matrix
<the rehearsal matrix> --out rates.json`. Laptop numbers are never thesis
data; a refusal there (laptop stalls) is evidence too.

Self-test: `python3 scripts/step_test.py --selftest` (needs PyYAML, as
`gen_plan.py` does).
