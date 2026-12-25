# inv.sh — sourced by the deploy scripts, never run: `. scripts/inv.sh "$1"`.
# Loads an inventory (deploy/inventory.env from Terraform, or
# deploy/inventory.compose.env from the fake cloud), moves to the repo root,
# and defines `on <ip> <cmd>` / `put <src> <ip>:<dst>` as root over SSH.
#
# Host keys: a fresh apply or `compose up` brings new VMs, often on the same
# IPs. The known_hosts file sits beside the inventory and is reset whenever
# the inventory is newer than it (every apply or gen-inventory.sh rewrites it).
INV=$(realpath "${1:?usage: $0 <inventory.env> ...}")
set -a
# shellcheck disable=SC1090
. "$INV"
set +a
: "${SSH_KEY:?$INV has no SSH_KEY}" "${PUBLIC_LOADGEN:?$INV has no PUBLIC_LOADGEN}"
: "${CONSENSUS_NODE_COUNT:?$INV has no CONSENSUS_NODE_COUNT}" "${ENVIRONMENT:?$INV has no ENVIRONMENT}"
cd "$(dirname "${BASH_SOURCE[0]}")/.."

# Only the thesis key, never a personal one: without IdentitiesOnly ssh offers
# every key of the SSH agent, without -F /dev/null also the keys that
# ~/.ssh/config names, and with a missing -i file it falls back to ~/.ssh/id_*.
# bootstrap_loadgen.sh also COPIES this key to the loadgen.
bad_key=
if [ ! -f "$SSH_KEY" ]; then
  bad_key="no key file at $SSH_KEY (SSH_KEY in $INV)"
elif [[ $(realpath "$SSH_KEY") == "$(realpath ~/.ssh)"/id_* ]]; then
  bad_key="$SSH_KEY is a personal key; make one for the thesis (ssh-keygen -f ~/.ssh/aws_thesis)"
fi
if [ -n "$bad_key" ]; then
  echo "$bad_key" >&2
  case $- in *i*) return 1 ;; esac # sourced by hand: do not close the terminal
  exit 1
fi

KNOWN_HOSTS=${INV%.env}.known_hosts
[ "$INV" -nt "$KNOWN_HOSTS" ] && rm -f "$KNOWN_HOSTS"
# ServerAliveInterval: AWS drops a connection after 350 silent seconds and tells
# neither end; without it a script then hangs while the servers bill.
SSH_OPTS=(-F /dev/null -i "$SSH_KEY" -o IdentitiesOnly=yes -o IdentityAgent=none -o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=30
          -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile="$KNOWN_HOSTS")
on() { local ip=$1; shift; ssh "${SSH_OPTS[@]}" "root@$ip" "$@"; }
put() { scp -q -r "${SSH_OPTS[@]}" "$1" "root@$2"; }

# The Hetzner token as /etc/thesis/hcloud.token (0600), over SSH stdin: it
# never goes into user_data, which the metadata service serves to the VM.
put_token() {
  printf '%s' "${HCLOUD_TOKEN:?}" | on "$1" \
    'install -d -m 700 /etc/thesis && (umask 077 && cat > /etc/thesis/hcloud.token) && chmod 600 /etc/thesis/hcloud.token'
}

# The public IPs of the consensus nodes, in order.
node_ips() { local i v; for i in $(seq 1 "$CONSENSUS_NODE_COUNT"); do v=PUBLIC_NODE$i; echo "${!v}"; done; }

# First-boot provisioning done: cloud-init on the clouds, fc-vm-init on Compose.
wait_ready() {
  local i
  for i in $(seq 1 60); do on "$1" true 2>/dev/null && break; sleep 5; done
  on "$1" 'if command -v cloud-init >/dev/null; then cloud-init status --wait >/dev/null; else
    for i in $(seq 1 300); do [ -e /run/fc-ready ] && exit 0; [ -e /run/fc-failed ] && exit 1; sleep 1; done; exit 1; fi' \
    || { echo "$1: first-boot provisioning did not finish cleanly" >&2; return 1; }
}
