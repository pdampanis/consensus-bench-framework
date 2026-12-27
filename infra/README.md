# infra/

The servers as code, and the container images. The runs use AWS (`aws/`). `main.tf` in this
folder is the earlier Hetzner setup and is not used.

## Steps
1. Build the images, from the repository root:
   `docker build -t paxi:6823d0b infra/paxi`
   `docker build -t oracles infra/oracles`
   `docker build -t hotstuff:dc01ac8 infra/hotstuff` (only the tests need it)
2. Check the Terraform, free and without a login:
   `cd infra/aws && terraform init && terraform validate && terraform test`
   You see `Success! The configuration is valid.` and `0 failed`.
3. Plan, free, needs `aws login` (`docs/REPLICATE.md` step 4):
   `terraform plan -var expires_at=$(date -d '+12 hours' +%s)`
   You see `Plan: 30 to add`.
4. Apply from the repository root with `scripts/aws/deploy.sh`. **Billing starts here.**
   Destroy with `scripts/aws/close_session.sh`, from the same machine (it holds the state file).

## Files
| Path | What it is |
|---|---|
| `aws/` | the cluster: 7 nodes, load generator, monitoring server; tests in `aws/tests/` |
| `aws/deadman.sh` | on every server: ends the server after its deadline |
| `aws/nvme-mount.sh` | on the nodes: puts the data on the local disk |
| `cloud-init.yaml` | packages and images that each server installs at first boot |
| `deadman/` | the timer of the dead-man switch |
| `paxi/`, `hotstuff/` | images of the measured systems, built from fixed source commits |
| `oracles/` | the native benchmark tools of etcd and Paxi, for the comparison |
| [probes/](probes/README.md) | small measurements of how host tools behave |
| `fakecloud/` | containers that act as servers, to rehearse the scripts (see `compose.yml`) |
| `main.tf`, `tests/` | the Hetzner setup and its tests, not used |
