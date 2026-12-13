#!/usr/bin/env bash
# ship_images.sh — ships the images that exist in no registry from this
# laptop's Docker to the VMs, then checks that each VM holds the same image:
#   paxi:6823d0b -> every consensus node (the provider gates on it)
#   oracles      -> the loadgen (G3 oracle clients, plan 1.10)
# The check is the image ID. The VMs' Docker may use the containerd image
# store, where `docker image inspect` shows the manifest digest instead; the
# config digest in the VM's `docker save` is the classic image ID, the one
# the laptop shows.
# Usage: scripts/ship_images.sh <inventory.env>
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"

ship() {  # ship <image> <ip>
  local want got
  want=$(docker image inspect -f '{{.Id}}' "$1")
  docker save "$1" | on "$2" docker load -q >/dev/null
  got=sha256:$(on "$2" "docker save $1 | tar -xO manifest.json | jq -r '.[0].Config'" \
    | sed -e 's|^blobs/sha256/||' -e 's|\.json$||')
  [ "$want" = "$got" ] || { echo "$1 on $2: image ID $got, laptop $want" >&2; return 1; }
  echo "$1 -> $2: image ID $got"
}

echo "laptop: paxi:6823d0b $(docker image inspect -f '{{.Id}}' paxi:6823d0b)," \
  "oracles $(docker image inspect -f '{{.Id}}' oracles)"
for ip in $(node_ips); do ship paxi:6823d0b "$ip"; done
ship oracles "$PUBLIC_LOADGEN"
