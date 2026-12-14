#!/usr/bin/env bash
# test-gen-inventory.sh — gen-inventory.sh against a stub `docker` (no
# Docker needed). It runs a copy of the script in a scratch tree, so the
# real deploy/inventory.compose.env is never touched.
# FAKE_VMS lists "<service> <state>" lines, as `docker ps -a` would.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir -p "$T/infra/fakecloud" "$T/bin"
cp "$HERE/gen-inventory.sh" "$T/infra/fakecloud/"
cat > "$T/bin/docker" <<'EOF'
#!/usr/bin/env bash
case "$1" in
  ps) state_wanted=; for a in "$@"; do [ "$a" = -a ] && state_wanted=all; done
      while read -r svc state; do
        [ -z "$svc" ] && continue
        if [ "$state_wanted" = all ]; then echo "$svc $state"; elif [ "$state" = running ]; then echo "$svc"; fi
      done <<<"$FAKE_VMS" ;;
  inspect) n=${!#}; n=${n#fc-}; case "$n" in node*) o=$((10 + ${n#node})) ;; loadgen) o=20 ;; *) o=21 ;; esac
      case "$3" in *public*) echo "172.31.250.$o" ;; *) echo "10.0.0.$o" ;; esac ;;
  *) echo "stub docker: unexpected $*" >&2; exit 2 ;;
esac
EOF
chmod +x "$T/bin/docker"

base=$'node1 running\nnode2 running\nnode3 running\nnode4 running\nloadgen running\nobs running'
fails=0
case_() {  # case_ <name> <expect: ok|refuse> <vms>
  local rc=0
  rm -f "$T/deploy/inventory.compose.env"
  FAKE_VMS=$3 PATH="$T/bin:$PATH" bash "$T/infra/fakecloud/gen-inventory.sh" > "$T/out" 2>&1 || rc=$?
  if { [ "$2" = ok ] && [ $rc -eq 0 ] && [ -s "$T/deploy/inventory.compose.env" ]; } ||
     { [ "$2" = refuse ] && [ $rc -ne 0 ] && [ ! -e "$T/deploy/inventory.compose.env" ]; }; then
    echo "ok    $1 ($(tail -1 "$T/out"))"
  else
    echo "FAIL  $1 (expected $2, exit $rc)"; sed 's/^/      /' "$T/out"; fails=$((fails + 1))
  fi
}

case_ "4 nodes, all running" ok "$base"
grep -q '^CONSENSUS_NODE_COUNT=4$' "$T/deploy/inventory.compose.env" || { echo "FAIL  node count is not 4"; fails=$((fails + 1)); }
case_ "7 nodes (profile scale), all running" ok "$base"$'\nnode5 running\nnode6 running\nnode7 running'
case_ "node4 exited" refuse "${base/node4 running/node4 exited}"
case_ "obs exited" refuse "${base/obs running/obs exited}"
case_ "node2 missing" refuse "${base/node2 running$'\n'/}"
case_ "no VM at all" refuse ""

[ "$fails" -eq 0 ] && echo "all gen-inventory cases pass" || exit 1
