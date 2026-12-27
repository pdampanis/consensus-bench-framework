# Check everything on a laptop

Nothing here starts a server or costs money. Never run `terraform apply` from this page.
The numbers of a laptop show that the code works. They are never data of the thesis.

**You need:** Linux, Docker, Java 21, Maven 3.9, Python 3.12, Terraform 1.7 or newer, and `promtool`.
Run each block from the root of the repository. The older, longer version of this page, with every test
and the unused Hetzner setup, is in git: `git show f4dff74:docs/LOCAL_TESTING.md`.

## 1. Build and test (about 7 minutes)

The tests start real clusters in Docker and need two images that no registry has. Build them once:

```bash
docker build -t paxi:6823d0b infra/paxi
docker build -t hotstuff:dc01ac8 infra/hotstuff
```

The full gate:

```bash
cd harness && mvn clean verify
```

You must see (count of 26 Dec 2026):

```
Tests run: 550, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

- **Compare the number, not only `BUILD SUCCESS`.** Once a build was green with only 90 tests (F76). The
  full run took 6 min 39 s on 26 Dec. A run under 4 minutes did not run everything.
- The count falls only when a decision names the removed test.
- The jar is `harness/target/consensus-bench-0.1.0-SNAPSHOT.jar` (77 MB).

One class, or several with commas:

```bash
cd harness && mvn -Dtest='ArgParserTest' -DfailIfNoTests=false test
```

### When a test fails

1. Read `harness/target/surefire-reports/<Class>.txt`. The first error is there, with its cause.
2. If it says that an image is missing, build the two images above.
3. If it says `client version 1.32 is too old`, Testcontainers is older than 1.21.4. Docker 29 needs
   1.21.4 or newer.
4. Look for containers of an earlier run: `docker ps -a --filter name=thesis-`. Every container of the
   harness has a name that starts with `thesis-`.
5. Run the class alone. Which tests belong to which system:
   [PER_ALGORITHM_TEST_GUIDE.md](PER_ALGORITHM_TEST_GUIDE.md).

## 2. One run on the laptop (about 10 seconds)

This starts three etcd nodes in Docker, sends 100 writes per second, and removes everything. It first
removes old containers named `thesis-*`, so do not run it beside the tests.

```bash
java -jar harness/target/consensus-bench-0.1.0-SNAPSHOT.jar \
  local-run --size 3 --rate 100 --duration 6 --warmup 2 -v
```

You see (without the lines that `-v` adds; a real run of 27 Dec):

```
committed(after warmup)=400 errors=0 throughput=100.0 ops/s
latency us: p50=3709 p95=8863 p99=15039 p99.9=24079 max=24079
results -> results-local/etcd/baseline/size3/local001
teardown complete — zero thesis-* containers remain
```

- `committed` is the rate times the seconds after the warm-up: 100 x 4.
- `manifest.json` in the results folder says `"status": "complete"` and `"environment": "local"`.
- A run in which 1 % or more of the writes do not commit says `"status": "failed"`. That is right: the
  program never makes up a number. A laptop can stall: one of six runs on 27 Dec failed like this, with
  a pause of about 5 s. Run it again. If it fails every time, it is a real problem.
- All options: [README.md](../README.md), "All options of `local-run`". What each file means:
  [examples/README.md](examples/README.md).

## 3. Terraform (under 1 minute, no login)

```bash
cd infra/aws && terraform init && terraform validate && terraform test
```

You see `Success! The configuration is valid.` and `Success! 13 passed, 0 failed.` The tests use a
simulated AWS. The first `init` downloads the AWS provider.

With a login (`aws login --profile thesis`, `export AWS_PROFILE=thesis`) the real plan is also free:

```bash
cd infra/aws && terraform plan -var expires_at=$(date -d '+12 hours' +%s)
```

You see `Plan: 30 to add`: 7 x `m8id.large`, 1 x `m8id.2xlarge`, 1 x `t3.medium`, and the network. The
servers cost 1.654 USD per hour without VAT, but only after an `apply`.

## 4. Prometheus files (a few seconds)

```bash
promtool check config observability/prometheus.yml
```

You see `SUCCESS`. Then every query that a run exports. The script turns each query into a rule, because
`promtool` can check rules:

```bash
python3 - > /tmp/eq-rules.yml <<'EOF'
print("groups:\n- name: export_queries\n  rules:")
for line in open('observability/export_queries.txt'):
    if line.strip() and not line.startswith('#'):
        name, query = [part.strip() for part in line.split('|', 1)]
        print(f"  - record: check:{name}\n    expr: {query}")
EOF
promtool check rules /tmp/eq-rules.yml
```

You see `SUCCESS: 27 rules found` (one for each query, 27 Dec 2026). This checks how the queries are written.
Whether the metrics exist shows only on servers.

Without `promtool`, use the one in the Prometheus image:
`docker run --rm -v "$PWD/observability/prometheus.yml:/p.yml:ro" --entrypoint promtool prom/prometheus:v2.53.0 check config /p.yml`

## 5. The other checks

| Command | You see | Time |
|---|---|---|
| `python3 analysis/analyse.py --selftest` | `selftest OK` | 4 s |
| `scripts/test_ops.sh` | `all ops cases pass` | under 2 min |
| `sha256sum -c .goldens.sha256` | 9 times `OK` | 1 s |

- The self-test prints a NOTE if `hdrhistogram` is not installed. For all of it:
  `pip install -r analysis/requirements.txt`.
- `test_ops.sh` tests the scripts of the campaign with simulated servers. Run it also after a change of
  `analysis/analyse.py`, because the scripts import it.

What a laptop cannot show: the first boot of a server, the real network, and the real metrics. The
canary shows them, on servers ([REPLICATE.md](REPLICATE.md)).
