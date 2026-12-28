#!/usr/bin/env bash
# ship_images.sh — ships the images that exist in no registry from this
# laptop's Docker to the VMs, then checks that each VM holds the same image:
#   paxi:6823d0b -> every consensus node (the provider gates on it)
#   oracles      -> the loadgen (G3 oracle clients, plan 1.10)
# The check is the config digest in the `docker save` stream, on both ends. It
# is the classic image ID. `docker image inspect` cannot be used: with the
# containerd image store, the default of a fresh Docker 29, it shows the
# manifest digest instead.
# Usage: scripts/ship_images.sh <inventory.env>
set -euo pipefail
. "$(dirname "$0")/inv.sh" "$1"

id_of='tar -xO manifest.json | jq -r ".[0].Config" | sed -e "s|^blobs/sha256/||" -e "s|\.json$||"'

ship() {  # ship <image> <ip>
  local want got
  want=sha256:$(docker save "$1" | bash -c "$id_of")
  docker save "$1" | on "$2" docker load -q >/dev/null
  got=sha256:$(on "$2" "docker save $1 | $id_of")
  [ "$want" = "$got" ] || { echo "$1 on $2: image ID $got, laptop $want" >&2; return 1; }
  echo "$1 -> $2: image ID $got"
}

for ip in $(node_ips); do ship paxi:6823d0b "$ip"; done
ship oracles "$PUBLIC_LOADGEN"
