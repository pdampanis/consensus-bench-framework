#!/usr/bin/env bash
# test-fc-vm-init.sh — a fake-cloud VM restarted with stale state in /run.
#
# `docker compose stop` (or a laptop reboot) keeps /run in the container's
# writable layer; a real VM's /run is a fresh tmpfs. This starts one VM from
# fakecloud-vm:local with the working copy of fc-vm-init and, before the
# first start, plants what a previous start leaves behind: old readiness
# markers, and pid files that name a live process (PID 1), which make
# dockerd refuse to start. Docker: run it under the lock.
#
# Usage: flock /tmp/cbt-mvn.lock infra/fakecloud/test-fc-vm-init.sh
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
C=fc-test-vm-init
T=$(mktemp -d)
trap 'docker rm -f -v "$C" >/dev/null 2>&1 || :; rm -rf "$T"' EXIT

mkdir -p "$T/run/docker/containerd"
echo stale > "$T/run/fc-ready"
echo stale > "$T/run/fc-failed"
echo 1 > "$T/run/docker.pid"
echo 1 > "$T/run/docker/containerd/containerd.pid"
echo "ssh-ed25519 AAAA test" > "$T/authorized_keys"

docker rm -f -v "$C" >/dev/null 2>&1 || :
docker create --name "$C" --privileged --init -e FC_SKIP_PULL=1 \
  -v "$HERE/fc-vm-init:/usr/local/sbin/fc-vm-init:ro" -v /var/lib/docker \
  fakecloud-vm:local >/dev/null
docker cp "$T/run/." "$C:/run/" >/dev/null
docker cp "$T/authorized_keys" "$C:/fc/authorized_keys" >/dev/null
docker start "$C" >/dev/null

fails=0
check() {  # check <name> <command...> — run inside the VM
  local name=$1; shift
  if docker exec "$C" sh -c "$*"; then echo "ok    $name"; else echo "FAIL  $name"; fails=$((fails + 1)); fi
}

for _ in $(seq 1 30); do docker exec "$C" docker info >/dev/null 2>&1 && break; sleep 2; done
check "dockerd starts despite a stale docker.pid" 'docker info >/dev/null 2>&1'
fresh='{ [ -e /run/fc-ready ] || [ -e /run/fc-failed ]; } && ! grep -qs stale /run/fc-ready /run/fc-failed'
for _ in $(seq 1 60); do docker exec "$C" sh -c "$fresh" 2>/dev/null && break; sleep 2; done
check "a readiness marker from this start" "$fresh"
check "no stale fc-ready" '! grep -qs stale /run/fc-ready'
check "no stale fc-failed" '! grep -qs stale /run/fc-failed'
check "containerd.pid is not the stale one" '[ "$(cat /run/docker/containerd/containerd.pid 2>/dev/null)" != 1 ]'

if [ "$fails" -eq 0 ]; then echo "all fc-vm-init restart cases pass"; else
  echo "$fails case(s) failed; /var/log/dockerd.log:"; docker cp "$C:/var/log/dockerd.log" - | tar -xO | tail -5 || :; exit 1; fi
