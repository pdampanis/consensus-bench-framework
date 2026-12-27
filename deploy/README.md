# deploy/

The list of server addresses that the scripts and the harness read. It is generated. Git ignores
it, because it holds real addresses. Never commit it.

## Steps
1. AWS: `scripts/aws/deploy.sh` writes `deploy/inventory.env` (`docs/REPLICATE.md`).
2. Rehearsal with containers as servers: start `infra/fakecloud/compose.yml`, then run
   `infra/fakecloud/gen-inventory.sh`. It writes `deploy/inventory.compose.env`.

## Files (after a deployment)
| File | What it is |
|---|---|
| `inventory.env` | public and private address of every server, node count and type, SSH key path |
| `inventory.known_hosts` | the SSH host keys of the current servers |
| `inventory.preflight.txt` | the last preflight report |
