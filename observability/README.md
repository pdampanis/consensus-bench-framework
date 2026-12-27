# observability/

Prometheus collects metrics from the servers. Grafana shows them. They explain and check a run.
Every number of the thesis comes from the harness files and `analysis/`, not from a dashboard.

## Steps
1. Learn it on a laptop: `cd observability/local-demo && docker compose up -d`.
   Grafana is on `localhost:3000`, Prometheus on `localhost:9090`. The login is in
   `docker-compose.yml`. Stop with `docker compose down`.
2. On AWS, `scripts/aws/setup.sh` starts both (it runs `scripts/deploy_obs.sh`). It fails if a
   server does not answer Prometheus. To open Grafana, use a tunnel, then `localhost:3000`.
   The options make ssh offer the thesis key only:
   `ssh -F /dev/null -o IdentitiesOnly=yes -o IdentityAgent=none -o UserKnownHostsFile=deploy/inventory.known_hosts -i ~/.ssh/aws_thesis -L 3000:localhost:3000 root@<PUBLIC_OBS from deploy/inventory.env>`
3. After the servers are gone, replay a collected snapshot. Use a copy of the snapshot:
   `cp -r <archive>/prometheus-snapshot /tmp/snapshot`
   `cd observability/offline && REPLAY_UID=$(id -u) SNAPSHOT_DIR=/tmp/snapshot docker compose up`
   Open `localhost:3000` and set the time range to the dates of the runs.

## Files
| Path | What it is |
|---|---|
| `prometheus.yml` | template of what to collect; `scripts/render_obs_config.sh` fills the addresses |
| `docker-compose.yml` | Prometheus and Grafana on the monitoring server |
| `export_queries.txt` | the queries that the harness saves into each run folder (`metrics/`) |
| `grafana/provisioning/` | the data source and the dashboards |
| `offline/` | replay of a snapshot |
| `local-demo/` | the laptop demo |
| `kafka-jmx-rules.yml` | Kafka metrics; the campaign does not measure Kafka |
