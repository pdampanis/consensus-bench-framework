#!/usr/bin/env bash
# test_ops.sh — offline checks of the campaign guard scripts (plan 2.4):
# deadman.sh (dry run on infra/tests/fixtures/servers.json), verify.sh (on a
# throwaway archive) and zero.sh (against a stub hcloud). No network, no
# Docker, no token.
# Usage: scripts/test_ops.sh
set -uo pipefail
S=$(cd "$(dirname "$0")" && pwd)
FIX=$S/../infra/tests/fixtures/servers.json
# A shell that sourced inv.sh exports a real cluster's VMs: they must not join the
# inventories below.
unset ${!PUBLIC_@} ${!PRIVATE_@} ${!CONSENSUS_NODE_@} SSH_KEY LOCATION ENVIRONMENT
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
fails=0
check() {  # check <name> <command...>: the command must succeed
  local name=$1; shift
  if "$@" >/dev/null 2>&1; then echo "ok    $name"; else echo "FAIL  $name"; fails=$((fails + 1)); fi
}
refuses() {  # refuses <text> <command...>: exits non-zero AND prints <text>
  local text=$1 out; shift; out=$("$@" 2>&1) && return 1; grep -q "$text" <<<"$out"; }
deletes() { "$S/deadman.sh" --dry-run --servers "$FIX" --now "$1" 2>&1 | sed -n 's/^dry-run: DELETE \/v1\/servers\/\([0-9]*\) .*/\1/p' | sort | tr '\n' ' '; }

# --- the Python tools run directly, as the runbook calls them ------------
check "gen_plan.py runs directly (executable, shebang)" "$S/gen_plan.py" --selftest
check "step_test.py runs directly (executable, shebang)" "$S/step_test.py" --selftest
check "test_corpus.py: the paper list works without the papers" python3 "$S/test_corpus.py"
check "g3.py runs directly (executable, shebang)" "$S/g3.py" --selftest
check "evidence.py runs directly (executable, shebang)" "$S/evidence.py" --selftest

# From here on ~ is a throwaway home, so no script can meet a real key. The
# inventories below name ~/.ssh/none.
export HOME=$T/home; mkdir -p "$HOME/.ssh"; echo thesis > "$HOME/.ssh/none"

# --- inv.sh: only the thesis key, never a personal one ----------------------
# ssh offers every key of a running SSH agent, and falls back to ~/.ssh/id_*
# when the -i file is missing: both would reach the servers with a work key.
inv() { printf 'PUBLIC_LOADGEN=192.0.2.20\nCONSENSUS_NODE_COUNT=0\nSSH_KEY=%s\nENVIRONMENT=compose\n' "$1" > "$T/key.env"; "${@:2}" bash -c '. "$1/inv.sh" "$2"; printf "%s\n" "${SSH_OPTS[@]}"' _ "$S" "$T/key.env"; }
check "inv: a missing key file is refused" refuses 'no key file' inv '~/.ssh/gone' env
echo work > "$HOME/.ssh/id_rsa"; ln -s id_rsa "$HOME/.ssh/alias"
check "inv: a default personal key is refused" refuses 'personal key' inv '~/.ssh/id_rsa' env
check "inv: also through a symlink" refuses 'personal key' inv '~/.ssh/alias' env
only_thesis() { local o; o=$(inv '~/.ssh/none' env) && grep -qx -- '-F' <<<"$o" && grep -qx '/dev/null' <<<"$o" && grep -qx 'IdentitiesOnly=yes' <<<"$o" && grep -qx 'IdentityAgent=none' <<<"$o"; }
check "inv: ssh offers only the inventory's key, not the agent's and not the ssh config's" only_thesis
keeps_alive() { inv '~/.ssh/none' env | grep -qx 'ServerAliveInterval=30'; }
check "inv: a silent connection is kept alive (AWS drops it after 350 s), a dead one ends" keeps_alive
rm "$HOME/.ssh/id_rsa" "$HOME/.ssh/alias"
# The guides load inv.sh by hand (`. scripts/inv.sh …`): an exit would close
# the reader's terminal, in the middle of paid work.
inv '~/.ssh/gone' env >/dev/null 2>&1
check "inv: a bad key does not close the terminal of a person" \
  sh -c "inv='$S/inv.sh' env='$T/key.env' bash --norc -ic '. \"\$inv\" \"\$env\"; echo alive' 2>/dev/null | grep -qx alive"

# --- deadman.sh ------------------------------------------------------------
check "deadman: before expires, deletes nothing" test -z "$(deletes 1799999999)"
check "deadman: past expires, deletes the nodes, not the loadgen or obs" \
  test "$(deletes 1800000001)" = "101 102 103 104 105 106 107 "
check "deadman: past expires + 86400, deletes the loadgen and obs too" \
  test "$(deletes 1800086401)" = "101 102 103 104 105 106 107 120 121 "
check "deadman: a thesis server without expires is reported, not deleted" \
  sh -c "'$S/deadman.sh' --dry-run --servers '$FIX' --now 1800086401 2>&1 | grep -q 'WARNING: thesis-manual'"
check "deadman: --servers without --dry-run is refused" \
  refuses 'for --dry-run only' "$S/deadman.sh" --servers "$FIX" --now 1800086401

# --- infra/aws/deadman.sh: the VM reads its own tags and ends itself --------
M=$T/aws; mkdir -p "$M/bin"
cat > "$M/bin/curl" <<'STUB'
#!/bin/sh
[ -n "${NO_IMDS:-}" ] && exit 28
for u; do :; done
case $u in */api/token) echo tok ;; */expires) echo "$EXPIRES" ;; */role) echo "$ROLE" ;; *) exit 22 ;; esac
STUB
printf '#!/bin/sh\necho "$NOW"\n' > "$M/bin/date"
printf '#!/bin/sh\necho "$*" >> "%s/systemctl.log"\n' "$M" > "$M/bin/systemctl"
chmod +x "$M/bin"/*
ends() {  # ends <role> <now> [args]: "yes" when the VM would power itself off (expires = 1800000000)
  : > "$M/systemctl.log"
  EXPIRES=${EXPIRES-1800000000} ROLE=$1 NOW=$2 PATH="$M/bin:$PATH" sh "$S/../infra/aws/deadman.sh" "${@:3}" > "$M/out" 2>&1; echo "$?" > "$M/rc"
  grep -qx poweroff "$M/systemctl.log" && echo yes || echo no; }
check "deadman aws: a node before its deadline stays" test "$(ends node 1799999999)" = no
check "deadman aws: a node past its deadline ends itself" test "$(ends node 1800000001)" = yes
check "deadman aws: the loadgen and obs get 24 h more" test "$(ends loadgen 1800086399) $(ends obs 1800086399)" = "no no"
check "deadman aws: then they end themselves too" test "$(ends loadgen 1800086401) $(ends obs 1800086401)" = "yes yes"
check "deadman aws: a dry run never ends a VM" test "$(ends node 1800000001 --dry-run) $(cat "$M/rc")" = "no 0"
check "deadman aws: a bad expires tag ends nothing and fails" test "$(EXPIRES=soon ends node 1800000001) $(cat "$M/rc")" = "no 1"
check "deadman aws: an unknown role ends nothing and fails" test "$(ends other 1900000000) $(cat "$M/rc")" = "no 1"
check "deadman aws: no metadata service ends nothing and fails" test "$(NO_IMDS=1 ends node 1800000001) $(cat "$M/rc")" = "no 1"

# --- verify.sh -------------------------------------------------------------
A=$T/archive
run() {  # run <run_id>: a complete run directory
  local d=$A/results/etcd/baseline/size3/$1
  mkdir -p "$d/metrics" "$d/logs"
  echo '{"status": "complete"}' > "$d/manifest.json"
  echo hlog > "$d/latency.hlog"; echo '{}' > "$d/validity.json"
  echo cpu > "$d/metrics/node_cpu.csv"; echo log > "$d/logs/node1.log"
}
run etcd-r75-b1; run etcd-r75-b2
# Lane C: campaign-run copies the plan to <out>/plan.tsv = results/plan.tsv.
printf 'run_id\tseed\tblock\texp\tsystem\tsize\tscenario\twindow\netcd-r75-b1\t7\t1\tE1\tetcd\t3\tbaseline\t300\netcd-r75-b2\t7\t2\tE1\tetcd\t3\tbaseline\t300\netcd-r75-b3\t7\t3\tE1\tetcd\t3\tbaseline\t300\n' > "$A/results/plan.tsv"
# Lane P: the campaign launch puts the rates.json its plan came from into <out>.
echo '{"etcd": {"3": {"r_max": 1000, "window": 300}}}' > "$A/results/rates.json"
printf 'etcd-r75-b3 node 2 lost its disk; rerun did not fit the window\n' > "$A/accepted-missing.txt"
mkdir -p "$A/prometheus-snapshot/01ABC" && echo chunk > "$A/prometheus-snapshot/01ABC/index"
# review B-R7: the runner's journal; its last line ends cut (a killed write).
printf '%s\n' '{"t":"2026-12-26T10:00:00Z","run_id":"etcd-r75-b2","outcome":"started","detail":""}' \
  '{"t":"2026-12-26T10:05:00Z","run_id":"etcd-r75-b2","outcome":"skipped","detail":"retry budget spent (resume): 2 attempts"}' \
  '{"t":"2026-12-26T10:06:00Z","run_id":"etcd-r75-b1","outcome":"ran","detail":""}' > "$A/results/journal.jsonl"
printf '{"t":"2026-12-26T10:07:00Z","run_id":"etcd-r' >> "$A/results/journal.jsonl"
(cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
safe() { "$S/verify.sh" "$A" 2>&1 | tail -1 | grep -qx 'SAFE TO DESTROY'; }
refused() { refuses "$1" "$S/verify.sh" "$A"; }

check "verify: a complete archive is SAFE" safe
mv "$A/results/etcd/baseline/size3/etcd-r75-b2/validity.json" "$T/v.json"
check "verify: a deleted validity.json is refused" refused 'FAIL  etcd-r75-b2: no run directory with all files'
check "verify: the FAIL names the row's last journal line (B-R7)" \
  refused 'last journal line: 2026-12-26T10:05:00Z skipped: retry budget spent (resume): 2 attempts'
check "verify: the count line says 'with all files' (N2)" \
  sh -c "'$S/verify.sh' '$A' | grep -q 'plan rows 3: 1 with all files, 0 skipped by design'"
mv "$T/v.json" "$A/results/etcd/baseline/size3/etcd-r75-b2/validity.json"
check "verify: restored, SAFE again" safe
# A campaign plan (rows with exp E1-E5) needs results/rates.json, the r_max
# analyse.py --rates reads; a canary, step or baseline plan does not.
mv "$A/results/rates.json" "$T/rates.json"; (cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: a campaign archive without rates.json is refused" refused 'FAIL  results/rates.json is missing or not JSON'
echo '{"etcd": {"3": ' > "$A/results/rates.json"; (cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: a rates.json that is not JSON is refused" refused 'FAIL  results/rates.json is missing or not JSON'
echo '{"etcd": {"5": {"r_max": 900}}}' > "$A/results/rates.json"; (cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: a rates.json without a plan pair's r_max is refused" refused 'FAIL  results/rates.json has no r_max for etcd n=3'
# review-B-P6 L2: the file the plan came from: r_max > 0, and a baseline
# row's window is rates.json's (gen_plan.py copies it verbatim).
echo '{"etcd": {"3": {"r_max": 0, "window": 300}}}' > "$A/results/rates.json"; (cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: an r_max of 0 is refused" refused 'FAIL  results/rates.json: r_max 0 for etcd n=3 is not > 0'
echo '{"etcd": {"3": {"r_max": 1000, "window": 400}}}' > "$A/results/rates.json"; (cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: a window other than the plan's baseline rows' is refused" refused 'FAIL  results/rates.json: window 400 for etcd n=3, the plan'"'"'s baseline rows have 300'
cp -r "$A" "$T/canary"; rm "$T/canary/results/rates.json"; sed -i 's/\tE1\t/\tCANARY\t/' "$T/canary/results/plan.tsv"
(cd "$T/canary/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: a canary archive needs no rates.json, SAFE" sh -c "'$S/verify.sh' '$T/canary' | tail -1 | grep -qx 'SAFE TO DESTROY'"
# review-B-P6 H1: the pilot baselines (exp E1 + one E5 kill) are launched
# with rates-e1.json, so their archive carries it like a campaign's.
cp -r "$T/canary" "$T/base"; sed -i 's/\tCANARY\t/\tE1\t/; /^etcd-r75-b2/{s/\tE1\t/\tE5\t/; s/\tbaseline\t300$/\tleader_kill\t900/}' "$T/base/results/plan.tsv"
(cd "$T/base/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: a baselines archive (E1 + E5) without rates.json is refused" \
  sh -c "! '$S/verify.sh' '$T/base' > '$T/base.out' 2>&1 && grep -q 'FAIL  results/rates.json is missing or not JSON' '$T/base.out' && grep -q '	E5	' '$T/base/results/plan.tsv'"
cp "$T/rates.json" "$T/base/results/rates.json"
(cd "$T/base/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: a baselines archive (E1 + E5) with its rates.json is SAFE (a kill row's window is its own)" \
  sh -c "'$S/verify.sh' '$T/base' | tail -1 | grep -qx 'SAFE TO DESTROY' && grep -q 'leader_kill	900' '$T/base/results/plan.tsv'"
mv "$T/rates.json" "$A/results/rates.json"; (cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
check "verify: rates.json back, SAFE again" safe
printf 'x' >> "$A/results/etcd/baseline/size3/etcd-r75-b1/latency.hlog"
check "verify: a changed byte fails sha256sum -c" refused 'FAIL  checksums differ'
(cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
echo 'etcd-r75-b3' > "$A/accepted-missing.txt"
check "verify: an accepted-missing line without a reason is refused" refused 'etcd-r75-b3 has no reason'
printf 'etcd-r75-b3 lost\n' > "$A/accepted-missing.txt"
# Lane P: a step ladder that stopped early lists its remaining steps in
# <out>/skipped.tsv (run_id, stopped_after, reason): skipped by design.
sums() { (cd "$A/results" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS); }
printf 'etcd-n3-step-r600\t7\t1\tSTEP\tetcd\t3\tbaseline\t100\netcd-n3-step-r700\t7\t1\tSTEP\tetcd\t3\tbaseline\t100\n' >> "$A/results/plan.tsv"; sums
check "verify: a step row with no run and no ledger line is refused" refused 'FAIL  etcd-n3-step-r600: no run directory with all files'
check "verify: a row with no journal line says so" refused 'last journal line: none for etcd-n3-step-r600'
printf 'run_id\tstopped_after\treason\netcd-n3-step-r600\tetcd-n3-step-r400,etcd-n3-step-r500\tladder stopped: 2 consecutive steps do not qualify under D22 (...)\netcd-n3-step-r700\tetcd-n3-step-r400,etcd-n3-step-r500\tladder stopped: 2 consecutive steps do not qualify under D22 (...)\n' > "$A/results/skipped.tsv"; sums
check "verify: steps in skipped.tsv are skipped by design, SAFE" safe
check "verify: the count line names them" sh -c "'$S/verify.sh' '$A' | grep -q '2 skipped by design (skipped.tsv)'"
printf 'run_id\tstopped_after\treason\netcd-n3-step-r600\tetcd-n3-step-r400,etcd-n3-step-r500\t\netcd-n3-step-r700\n' > "$A/results/skipped.tsv"; sums
check "verify: a skipped.tsv line without its stop or reason is refused" refused 'skipped.tsv: etcd-n3-step-r600 needs stopped_after'
# review-B-P L1: only a STEP row can be skipped by design, and the ledger
# line must be well-formed (an empty field must not shift the next one in).
G='ladder stopped: 2 consecutive steps do not qualify under D22'
ledger() { printf 'run_id\tstopped_after\treason\n%s\n' "$@" > "$A/results/skipped.tsv"; sums; }
ledger "etcd-n3-step-r600	x,y	$G" "etcd-n3-step-r700	x,y	$G" "etcd-r75-b3	x,y	$G"
check "verify: a campaign row in skipped.tsv is refused" refused 'skipped.tsv: etcd-r75-b3 is not a STEP row'
ledger "etcd-n3-step-r600		x,y	$G" "etcd-n3-step-r700	x,y	$G"
check "verify: an empty stopped_after field is refused (no tab merge)" refused 'skipped.tsv: etcd-n3-step-r600 needs stopped_after'
ledger "etcd-n3-step-r600	x	$G" "etcd-n3-step-r700	x,x	$G"
check "verify: one stopping step is refused" refused 'skipped.tsv: etcd-n3-step-r600 needs stopped_after'
check "verify: a repeated stopping step is refused" refused 'skipped.tsv: etcd-n3-step-r700 needs stopped_after'
printf 'run_id\tstopped_after\treason\netcd-n3-step-r600\tx,y\tladder stopped\netcd-n3-step-r700\tx,y\tladder stopped\n' > "$A/results/skipped.tsv"; sums
rm -rf "$A/prometheus-snapshot/01ABC"
check "verify: an empty TSDB snapshot is refused" refused 'snapshot is empty'

# --- zero.sh (stub hcloud on PATH) -----------------------------------------
mkdir -p "$T/bin"
printf '#!/bin/sh\ncat "%s/$1.list" 2>/dev/null\n' "$T" > "$T/bin/hcloud"; chmod +x "$T/bin/hcloud"
: > "$T/server.list"; : > "$T/primary-ip.list"
check "zero: empty lists pass" env HCLOUD_TOKEN=dummy PATH="$T/bin:$PATH" "$S/zero.sh"
echo "42  thesis-loadgen  running" > "$T/server.list"
check "zero: a server left is refused" refuses 'servers left' env HCLOUD_TOKEN=dummy PATH="$T/bin:$PATH" "$S/zero.sh"
: > "$T/server.list"; echo "7  primary_ip-7  ipv4" > "$T/primary-ip.list"
check "zero: a primary IP left is refused" refuses 'primary IPs left' env HCLOUD_TOKEN=dummy PATH="$T/bin:$PATH" "$S/zero.sh"
check "zero: no HCLOUD_TOKEN is refused (never the CLI's active project)" \
  refuses 'HCLOUD_TOKEN' env -u HCLOUD_TOKEN PATH="$T/bin:$PATH" "$S/zero.sh"

# --- zero_aws.sh (stub aws on PATH) -----------------------------------------
cat > "$T/bin/aws" <<STUB
#!/bin/sh
[ -n "\${AWS_FAIL:-}" ] && { echo "Your session has expired" >&2; exit 255; }
# An AWS_ACCESS_KEY_ID in the shell wins over the variable AWS_PROFILE, not over --profile.
[ "\$1 \$2 \$AWS_REGION" = "--profile thesis eu-north-1" ] || { echo "wrong account or region: \$*" >&2; exit 255; }
shift 2
[ "\$2" != get-caller-identity ] || { echo 123456789012; exit 0; }
[ "\$2" != describe-instances ] || case "\$*" in *pending,running,stopping,stopped*) ;; *) echo "a state is missing" >&2; exit 255 ;; esac
cat "$T/aws.\$2" 2>/dev/null; exit 0
STUB
chmod +x "$T/bin/aws"
zero_aws() { env AWS_PROFILE=thesis PATH="$T/bin:$PATH" "$@" "$S/zero_aws.sh"; }
check "zero_aws: nothing left passes" sh -c "AWS_PROFILE=thesis PATH='$T/bin:$PATH' '$S/zero_aws.sh' | grep -q '^ZERO'"
check "zero_aws: it names the account it looked at" sh -c "AWS_PROFILE=thesis PATH='$T/bin:$PATH' '$S/zero_aws.sh' | grep -q 'account 123456789012, eu-north-1'"
for what in describe-instances describe-volumes describe-addresses list-schedules; do
  echo "left-1" > "$T/aws.$what"
  check "zero_aws: something left in $what is refused" refuses 'NOT ZERO' zero_aws
  rm "$T/aws.$what"
done
check "zero_aws: an expired login is not ZERO" refuses 'expired' zero_aws AWS_FAIL=1
check "zero_aws: no AWS_PROFILE is refused (never another account)" refuses 'AWS_PROFILE' env -u AWS_PROFILE PATH="$T/bin:$PATH" "$S/zero_aws.sh"

# --- stub ssh/scp: the remote command runs HERE, remote-side stubs first ---
# RLOG gets "<host> <command>" per ssh call. The inventory is a throwaway.
L=$T/lbin RB=$T/rbin RLOG=$T/remote.log; mkdir -p "$L" "$RB"
printf '#!/usr/bin/env bash\necho "${@: -2:1} ${!#}" >> "%s"\nPATH="%s:$PATH" bash -c "${!#}"\n' "$RLOG" "$RB" > "$L/ssh"
printf '#!/bin/sh\nexit 0\n' > "$L/scp"
printf '#!/bin/sh\nexit 0\n' > "$RB/chmod"
printf '#!/bin/sh\n[ "$1" = "${FAIL_SYSTEMCTL:-}" ] && exit 1; [ "$1" = is-active ] && echo active; exit 0\n' > "$RB/systemctl"
printf '#!/bin/sh\n[ -n "${DEADMAN_401:-}" ] && { echo "curl: (22) The requested URL returned error: 401" >&2; exit 22; }; exit 0\n' > "$RB/thesis-deadman"
chmod +x "$L"/* "$RB"/*
printf 'PUBLIC_LOADGEN=192.0.2.20\nCONSENSUS_NODE_COUNT=0\nSSH_KEY=~/.ssh/none\nENVIRONMENT=compose\n' > "$T/inv.env"
remote() { PATH="$L:$PATH" "$@"; }

# --- install_deadman.sh (this laptop has systemd, so the systemd branch runs)
installs() { remote "$S/install_deadman.sh" "$T/inv.env" 2>&1 | grep -q 'live dry run: ok'; }
check "install_deadman: timer and live dry run ok" installs
check "install_deadman: says that the timer is active, with no empty next time" \
  sh -c "PATH='$L:$PATH' '$S/install_deadman.sh' '$T/inv.env' 2>&1 | grep -qx '   timer active'"
check "install_deadman: a failing systemctl enable fails the install" \
  refuses 'LOADGEN' env FAIL_SYSTEMCTL=enable PATH="$L:$PATH" "$S/install_deadman.sh" "$T/inv.env"
check "install_deadman: an inactive timer fails the install" \
  refuses 'LOADGEN' env FAIL_SYSTEMCTL=is-active PATH="$L:$PATH" "$S/install_deadman.sh" "$T/inv.env"
check "install_deadman: a 401 from the API fails the install" \
  refuses '401' env DEADMAN_401=1 PATH="$L:$PATH" "$S/install_deadman.sh" "$T/inv.env"
# On AWS the first boot has installed the switch: check it, copy nothing.
sed 's/ENVIRONMENT=compose/ENVIRONMENT=aws/' "$T/inv.env" > "$T/aws.env"
aws_install() { : > "$RLOG"; rm -f "$T/scp.log"; env PATH="$T/scpbin:$L:$PATH" DEADMAN_WAIT=1 "$@" "$S/install_deadman.sh" "$T/aws.env"; }
mkdir -p "$T/scpbin"; printf '#!/bin/sh\necho "$*" >> "%s/scp.log"\n' "$T" > "$T/scpbin/scp"; printf '#!/bin/sh\nexit 0\n' > "$T/scpbin/sleep"; chmod +x "$T/scpbin"/*
aws_ok() { aws_install HCLOUD_TOKEN=secret | grep -q 'live dry run: ok' && [ ! -e "$T/scp.log" ] && ! grep -q 'hcloud' "$RLOG"; }
check "install_deadman aws: timer and dry run ok, no token and no file sent" aws_ok
check "install_deadman aws: an inactive timer fails and names the VM" refuses 'NO dead-man switch on: LOADGEN' aws_install FAIL_SYSTEMCTL=is-active
check "install_deadman aws: a failing dry run fails and names the VM" refuses 'NO dead-man switch on: LOADGEN' aws_install DEADMAN_401=1
# Right after the apply a VM has no SSH yet, and jq only when cloud-init has
# installed it. The stub: DEAD hosts refuse the key; the first SLOW calls to a
# host get no SSH; the next NOJQ calls find curl but no jq (nor anything else).
W=$T/wbin; mkdir -p "$W" "$T/nojq"
printf '#!/bin/sh\nexit 0\n' > "$W/sleep"
ln -s "$(command -v curl)" "$(command -v bash)" "$T/nojq/"
cat > "$W/ssh" <<STUB
#!/usr/bin/env bash
host=\${@: -2:1}; echo x >> "$T/calls.\$host"; n=\$(wc -l < "$T/calls.\$host")
case " \${DEAD:-} " in *" \$host "*) echo "\$host: Permission denied (publickey)." >&2; exit 255 ;; esac
[ "\$n" -gt "\${SLOW:-0}" ] || exit 255
case "\${!#}" in "\${DROP:-none}"*) [ "\$host" = root@192.0.2.20 ] && { echo "Connection timed out" >&2; exit 255; } ;; esac
[ "\$n" -gt \$((\${SLOW:-0} + \${NOJQ:-0})) ] || { PATH="$T/nojq" bash -c "\${!#}"; exit; }
exec "$L/ssh" "\$@"
STUB
chmod +x "$W"/*
sed 's/^PUBLIC_LOADGEN/PUBLIC_OBS=192.0.2.21\n&/' "$T/inv.env" > "$T/inv2.env"
fresh() { rm -f "$T"/calls.*; env PATH="$W:$L:$PATH" "$@" "$S/install_deadman.sh" "$T/inv2.env" > "$T/fresh.out" 2>&1; }
says() { grep -q "$1" "$T/fresh.out"; }
fresh SLOW=3; check "install_deadman: waits for SSH on a fresh VM" test "$? $(grep -c 'live dry run: ok' "$T/fresh.out")" = "0 2"
fresh NOJQ=3; check "install_deadman: waits for jq when curl is already there" test "$? $(grep -c 'live dry run: ok' "$T/fresh.out")" = "0 2"
fresh DEAD=root@192.0.2.20 DEADMAN_WAIT=1; check "install_deadman: a VM that is never ready fails the install" test $? = 1
check "install_deadman: that VM is named" says 'NO dead-man switch on: LOADGEN\.'
check "install_deadman: the reason is ssh's own" says 'Permission denied (publickey)'
check "install_deadman: the other VM still gets the switch" says 'live dry run: ok'
fresh DEAD='root@192.0.2.20 root@192.0.2.21' DEADMAN_WAIT=1
check "install_deadman: one time budget for all VMs (the second dead VM gets one try)" test "$(wc -l < "$T/calls.root@192.0.2.21")" = 1
# One dropped SSH call is not "no systemd": the VM would stay without a timer.
fresh DROP='[ -d /run/systemd'; check "install_deadman: a dropped SSH call fails the install" test $? = 1
check "install_deadman: the VM of the dropped call is named" says 'NO dead-man switch on: LOADGEN\.'
check "install_deadman: after a dropped call the other VM still gets the switch" says 'live dry run: ok'
# A second apply (a new expires_at) must not replace the servers: any edit of
# cloud-init.yaml or a new SSH key would, with the uncollected results on them.
check "main.tf: user_data and ssh_keys never replace a server" \
  grep -Eq '^ *ignore_changes *= *\[user_data, ssh_keys\]' "$S/../infra/main.tf"
check "aws/main.tf: user_data, key and image never replace or stop a server" \
  grep -Eq '^ *ignore_changes *= *\[user_data, key_name, ami\]' "$S/../infra/aws/main.tf"

# --- offline Grafana replay: without the flag Prometheus v2.53 looks in
# /prometheus/data, not in the mounted snapshot, and stops at once -------
OFF=$S/../observability/offline/docker-compose.yml
check "offline replay: Prometheus reads the folder where the snapshot is mounted" \
  sh -c "grep -q 'SNAPSHOT_DIR:?.*}:/prometheus$' '$OFF' && grep -q -- '- --storage.tsdb.path=/prometheus$' '$OFF'"

# --- g3.sh: bad numbers are refused before anything is started or reached ----
check "g3: a rate that is not a positive integer is refused, nothing started" \
  refuses 'positive integers' "$S/g3.sh" "$T/inv.env" "$T/g3" 22.5
check "g3: a zero measure is refused, nothing started" \
  refuses 'positive integers' "$S/g3.sh" "$T/inv.env" "$T/g3" 225 60 0
# Review B-R8 M1: the command text. Every native container is named, and the
# name is removed before and after each oracle-run (a killed CLI leaves it up).
check "g3: an unknown system is refused, nothing started" \
  refuses 'SYSTEMS is' env SYSTEMS="etcd raft" "$S/g3.sh" "$T/inv.env" "$T/g3" 225
named() { [ "$(grep -c 'docker run ' "$S/g3.sh")" = "$(grep -c 'docker run --rm --name thesis-g3-native ' "$S/g3.sh")" ]; }
check "g3: every native docker run is named thesis-g3-native" named
bracketed() { [ "$(awk '/^ *native_gone \|\|/{printf "gone "} /oracle-run --system/{printf "run "}' "$S/g3.sh")" = "gone run gone " ]; }
check "g3: the native container is removed before and after the oracle-run" bracketed
check "g3: etcd's benchmark prints --precise percentiles" grep -q 'oracles benchmark --precise' "$S/g3.sh"

# --- preflight.sh: on hetzner, every VM's dead-man dry run must reach the API
printf 'PUBLIC_LOADGEN=192.0.2.20\nPUBLIC_OBS=192.0.2.21\nCONSENSUS_NODE_COUNT=0\nSSH_KEY=~/.ssh/none\nENVIRONMENT=hetzner\n' > "$T/hz.env"
dryrun() { env "$@" PATH="$L:$PATH" "$S/preflight.sh" "$T/hz.env" 2>&1 | grep 'LOADGEN: dead-man dry run'; }
check "preflight: hetzner dead-man dry run passes" sh -c "$(declare -f dryrun); S='$S' T='$T' L='$L'; dryrun X=1 | grep -q '^PASS'"
check "preflight: a 401 from the API is a FAIL" sh -c "$(declare -f dryrun); S='$S' T='$T' L='$L'; dryrun DEADMAN_401=1 | grep -q '^FAIL'"

# On AWS: no token, and the nodes' data dirs must lie on the local NVMe disk.
printf 'PUBLIC_NODE1=192.0.2.11\nPRIVATE_NODE1=10.0.0.11\nPUBLIC_LOADGEN=192.0.2.20\nPUBLIC_OBS=192.0.2.21\nCONSENSUS_NODE_COUNT=1\nSSH_KEY=~/.ssh/none\nENVIRONMENT=aws\n' > "$T/awspf.env"
printf '#!/bin/sh\nfor d; do :; done\n[ "$d" = "${ON_ROOT:-}" ] && echo /dev/nvme0n1p1 || echo "/dev/nvme1n1[$d]"\n' > "$RB/findmnt"; chmod +x "$RB/findmnt"
printf '#!/bin/sh\ncase "$*" in *sources*) echo "^* ${TIME_SRC:-169.254.169.123}  3 4 377 9 +2us" ;; *) echo "Leap status     : Normal" ;; esac\n' > "$RB/chronyc"; chmod +x "$RB/chronyc"
pf() { env PATH="$L:$PATH" "$@" "$S/preflight.sh" "$T/awspf.env" 2>&1; }
line() { local want=$1; shift; pf "$@" > "$T/pf.out"; grep -q "$want" "$T/pf.out"; }
check "preflight aws: the timer check asks for no token" line '^PASS  LOADGEN: dead-man timer active$' X=1
check "preflight aws: the dead-man dry run is checked" line '^FAIL  LOADGEN: dead-man dry run' DEADMAN_401=1
check "preflight aws: data dirs on the NVMe disk pass" line '^PASS  node1: docker, containerd, /root and /var/tmp on the local NVMe disk' X=1
for d in /var/lib/docker /var/lib/containerd /root /var/tmp; do
  check "preflight aws: $d on the network disk is a FAIL" line '^FAIL  node1: docker, containerd, /root and /var/tmp on the local NVMe disk' ON_ROOT=$d
done
check "preflight aws: a clock on the Amazon time source passes" line '^PASS  node1: chrony in sync' X=1
check "preflight aws: a clock on another source is a FAIL" line '^FAIL  node1: chrony in sync' TIME_SRC=185.125.190.57
check "preflight aws: a missing node_facts.tsv is a FAIL, as on hetzner" line '^FAIL  loadgen: node_facts.tsv missing' X=1

# --- disk_guard.sh: the fullest of the disks that hold data counts ---------
printf '#!/bin/sh\nn=0; for d; do case $d in /*) n=1 ;; esac; done\necho "Filesystem 1024-blocks Used Available Capacity Mounted"\nfor d; do case $d in / | /var/lib/docker) echo "x 1 1 52428800 1%% $d" ;; /root) echo "y 1 1 ${ROOT_KB:-52428800} 1%% $d" ;; esac; done\n' > "$RB/df"; chmod +x "$RB/df"
check "disk_guard: enough space everywhere passes" env PATH="$L:$PATH" "$S/disk_guard.sh" "$T/inv.env"
check "disk_guard: a full /root on its own disk is LOW" refuses 'LOW DISK' env ROOT_KB=1048576 PATH="$L:$PATH" "$S/disk_guard.sh" "$T/inv.env"
rm "$RB/df"

# --- watch_once.sh: a plan of 14 rows on a stub loadgen --------------------
O=$T/once; mkdir -p "$O/bin"
printf '#!/usr/bin/env bash\ncd "%s" && exec bash -c "${!#}"\n' "$O" > "$O/bin/ssh"
printf '#!/bin/sh\n[ -n "${NO_TAG:-}" ] || echo "role=loadgen: ends itself in ${LEFT:-122400} s"\n' > "$O/bin/thesis-deadman"
printf '#!/bin/sh\nexit ${DEAD:-0}\n' > "$O/bin/pgrep"; chmod +x "$O/bin/"*
plan14() {  # 6 etcd E1 runs, 6 tendermint E1 runs, 2 tendermint kills; 9 done, 1 running
  rm -rf "$O/res"; mkdir -p "$O/res"; python3 - "$O/res" <<'PY'
import json, os, sys
R = sys.argv[1]
rows = [("E1", s, z, "baseline", b) for s, z in (("etcd", 3), ("tendermint", 4)) for b in range(1, 7)] + [("E5", "tendermint", 4, "leader_kill", b) for b in (1, 2)]
ids = [f"{s}-{x}-b{b}" for x, s, z, c, b in rows]
with open(f"{R}/plan.tsv", "w") as f:
    f.write("run_id\texp\tsystem\tsize\tscenario\trate_pct\n")
    for r, (x, s, z, c, b) in zip(ids, rows): f.write(f"{r}\t{x}\t{s}\t{z}\t{c}\t75\n")
with open(f"{R}/journal.jsonl", "w") as f:
    for i, r in enumerate(ids[:10]):
        f.write(json.dumps({"run_id": r, "outcome": "started", "duration_s": 0, "detail": ""}) + "\n")
        if i < 9: f.write(json.dumps({"run_id": r, "outcome": "ran", "duration_s": 300, "detail": ""}) + "\n")
for r in ids[:9]:
    os.makedirs(f"{R}/x/{r}"); json.dump({"valid": True, "gates": [{"gate": "loadgen_cpu", "state": "PASS"}]}, open(f"{R}/x/{r}/validity.json", "w"))
PY
  echo '== launch now' > "$O/res.log"
}
invalid() { for r in "$@"; do echo '{"valid": false, "gates": [{"gate": "loadgen_cpu", "state": "FAIL"}]}' > "$O/res/x/$r/validity.json"; done; }
once() { env PATH="$O/bin:$PATH" "$@" "$S/watch_once.sh" "$T/inv.env" res 2>&1; }
says() { local want=$1 out; shift; out=$(once "$@"); grep -q "$want" <<<"$out"; }
plan14
check "watch_once: a healthy plan raises no alarm" once X=1
check "watch_once: the counts add up to the plan" says 'plan 14 = 9 complete + 0 failed + 0 skipped by design + 5 left; 9 judged, 0 not valid' X=1
check "watch_once: a deadline before the end of the runs" says '^ALARM deadline: the nodes end in 1.0 h' LEFT=90000
check "watch_once: a deadline that cannot be read" says '^ALARM deadline: .*cannot be read' NO_TAG=1
check "watch_once: a runner that is gone" says '^ALARM dead' DEAD=1
invalid etcd-E1-b2
check "watch_once: a cell that falls below 6 valid runs is named" says '^ALARM cell-E1-etcd-3-75---: .* only 5 valid runs .*etcd-E1-b2' X=1
check "watch_once: exit 1 with an alarm" sh -c "PATH='$O/bin:$PATH' '$S/watch_once.sh' '$T/inv.env' res; test \$? = 1"
# D56: a base cell has 8 planned runs and may lose two.
plan14; printf 'etcd-E1-b%s\tE1\tetcd\t3\tbaseline\t75\n' 7 8 >> "$O/res/plan.tsv"; invalid etcd-E1-b1 etcd-E1-b2
no_cell_alarm() { ! says '^ALARM cell-' X=1; }
check "watch_once: a cell of 8 may lose two runs" no_cell_alarm
invalid etcd-E1-b3
check "watch_once: a cell of 8 that loses three is named" says '^ALARM cell-E1-etcd-3-75---: .* only 5 valid runs' X=1
plan14; invalid tendermint-E1-b1 tendermint-E1-b2 tendermint-E1-b3
check "watch_once: one system whose runs all fail a gate, a third of all runs" says '^ALARM gate-loadgen_cpu-tendermint-baseline: .*3 of 3' X=1
plan14; printf '%s\n' '{"run_id": "etcd-E1-b1", "outcome": "skipped", "detail": "retry budget spent (resume): 2 attempts"}' '{"run_id": "etcd-E1-b2", "outcome": "skipped", "detail": "already complete (resume)"}' '{"run_id": "etcd-E' >> "$O/res/journal.jsonl"
check "watch_once: a spent retry budget is a failed run, a resumed one is not" says '= 8 complete + 1 failed' X=1
check "watch_once: each failed run has its own alarm, so the second one is announced too" says '^ALARM failed-etcd-E1-b1: ' X=1
# E5: the predictions need 3 of 3 Paxos kills and 20 of 30 for etcd and CometBFT.
kills() { plan14; for i in $(seq "$2"); do printf 'k%s\tE5\t%s\t3\tleader_kill\t50\n' "$i" "$1"; done >> "$O/res/plan.tsv"; for i in $(seq "$3"); do mkdir -p "$O/res/x/k$i"; invalid "k$i"; done; }
kills paxos 3 1
check "watch_once: one invalid Paxos kill of three is named" says '^ALARM cell-E5-paxos-3-50---: .* only 2 valid runs of the 3 .*k1' X=1
kills etcd 30 10
check "watch_once: 30 etcd kills may lose ten" no_cell_alarm
kills etcd 30 11
check "watch_once: the eleventh lost etcd kill is named" says '^ALARM cell-E5-etcd-3-50---: .* only 19 valid runs of the 20' X=1
plan14; echo 'x BLOCK ABORTED: 3 consecutive cells failed' >> "$O/res.log"
check "watch_once: an abort" says '^ALARM aborted' X=1
echo '== launch again' >> "$O/res.log"
check "watch_once: a relaunch clears the old abort" once X=1
touch -d '-40 min' "$O/res.log"
check "watch_once: a silent log" says '^ALARM silent: .* 40 min' X=1
printf '#!/bin/sh\nexit 255\n' > "$O/bin/ssh"
check "watch_once: no answer is exit 2, not a verdict" sh -c "PATH='$O/bin:$PATH' '$S/watch_once.sh' '$T/inv.env' res; test \$? = 2"

# --- campaign_watchdog.sh: plan mode collects once per block (review B2 M2) -
# runPlan's heartbeat names each ROW's system and size, so they change inside
# a block. Rows of blocks 1-2 from gen_plan.py (seed 7, its selftest rates);
# cells_total = 84, so block 2 completes at the last heartbeat. Stub ssh
# serves one heartbeat per poll; the stub collect.sh logs the heartbeat it
# was called at.
W=$T/wd; mkdir -p "$W/scripts" "$W/bin"
cp "$S/campaign_watchdog.sh" "$S/inv.sh" "$S/disk_guard.sh" "$W/scripts/"
printf '#!/bin/sh\necho $(( $(cat "%s/n") - 1 )) >> "%s/collects"\n' "$W" "$W" > "$W/scripts/collect.sh"
cat > "$W/bin/ssh" <<'STUB'
#!/usr/bin/env bash
case "${!#}" in
  *heartbeat.json*) n=$(cat "$WD/n")
    if [ -f "$WD/hb.$n" ]; then cat "$WD/hb.$n"; echo $((n + 1)) > "$WD/n"
    else touch "$WD/done"; cat "$WD/hb.$((n - 1))"; fi ;;
  df*) ip=${@: -2:1}; f=$WD/gib.${ip#root@}.$(( $(cat "$WD/n") - 1 ))   # this poll's free GiB, "-" = no answer
    if [ -f "$f" ]; then g=$(cat "$f"); [ "$g" = - ] && exit 255; echo $((g * 1048576)); else echo 999999999; fi ;;
esac
STUB
chmod +x "$W/scripts/collect.sh" "$W/bin/ssh"
b1="tendermint:4 tendermint:4 etcd:7 epaxos:3 tendermint:4 etcd:3 paxos:3 epaxos:3 epaxos:3 \
  epaxos:3 paxos:3 tendermint:7 paxos:3 epaxos:3 etcd:3 etcd:3 paxos:3 tendermint:4 \
  epaxos:3 etcd:3 etcd:3 paxos:3 tendermint:4 etcd:3 tendermint:4 paxos:3 epaxos:3 paxos:3 \
  paxos:3 epaxos:3 tendermint:4 etcd:3 etcd:3 etcd:5 tendermint:4 etcd:3 paxos:3 epaxos:3 \
  paxos:3 etcd:3 epaxos:3"
b2="tendermint:4 epaxos:3 etcd:3 tendermint:4 tendermint:4 paxos:3 paxos:3 paxos:3 paxos:3 \
  epaxos:3 etcd:3 tendermint:4 epaxos:3 etcd:3 epaxos:3 epaxos:3 tendermint:4 etcd:3 \
  tendermint:4 etcd:3 tendermint:4 paxos:3 epaxos:3 epaxos:3 etcd:3 paxos:3 epaxos:3 \
  paxos:3 paxos:3 etcd:5 etcd:7 paxos:3 epaxos:3 etcd:3 tendermint:4 paxos:3 paxos:3 \
  epaxos:3 tendermint:7 etcd:3 epaxos:3 etcd:3 etcd:3"
i=0
for b in 1 2; do
  rows=$b1; [ "$b" = 2 ] && rows=$b2
  for r in $rows; do
    i=$((i + 1))
    printf '{"t": "2099-01-01T00:00:00Z", "system": "%s", "cluster_size": %s, "block": %s, "cells_total": 84, "cells_done": %s, "failed": 0, "abort_reason": null}\n' \
      "${r%:*}" "${r#*:}" "$b" "$i" > "$W/hb.$i"
  done
done
printf 'PUBLIC_LOADGEN=192.0.2.20\nCONSENSUS_NODE_COUNT=0\nSSH_KEY=~/.ssh/none\nENVIRONMENT=compose\n' > "$W/inv.env"
watch_all() {  # run the watchdog over every $W/hb.<n>; prints the heartbeats it collected at
  rm -f "$W/done" "$W/collects"; echo 1 > "$W/n"
  WD=$W PATH="$W/bin:$PATH" COLLECT_DEST=$T/dest "$W/scripts/campaign_watchdog.sh" "$W/inv.env" 0 1800 > "$W/out" 2>&1 &
  local wpid=$!
  for _ in $(seq 1 600); do [ -e "$W/done" ] && break; sleep 0.1; done
  kill "$wpid" 2>/dev/null; wait "$wpid" 2>/dev/null
  [ ! -e "$W/collects" ] || tr '\n' ' ' < "$W/collects"
}
collected=$(watch_all)
check "watchdog: plan blocks 1-2 -> 2 collections, at heartbeats 42 and 84 (got: ${collected:-none})" \
  test "$collected" = "42 84 "

# CR-22: a relaunch that stops before its first row (unreadable journal) names
# the plan's first row, with cells_done 0. That is not the end of block 2.
rm -f "$W"/hb.*
i=0
for h in '1 1 null' '2 2 null' '1 0 "journal.jsonl is unreadable"' '2 3 null'; do
  i=$((i + 1)); read -r b d a <<<"$h"
  printf '{"t": "2099-01-01T00:00:00Z", "system": "etcd", "cluster_size": 3, "block": %s, "cells_total": 3, "cells_done": %s, "failed": 0, "abort_reason": %s}\n' \
    "$b" "$d" "$a" > "$W/hb.$i"
done
collected=$(watch_all)
check "watchdog: a plan that stops before its first row ends no block (got: ${collected:-none})" \
  test "$collected" = "2 4 "
check "watchdog: and raises BLOCK ABORTED" grep -q 'BLOCK ABORTED.*unreadable' "$W/out"

# Review CR-B S1: the breaker stops block 3; the relaunch skips blocks 1-2, so
# the heartbeat names block 2 again while block 3 is retried. Block 3 has not
# ended there: it is collected once, at its real end (heartbeat 5).
rm -f "$W"/hb.*
i=0
for h in '2 2 null' '3 3 "3 cells in a row failed"' '2 2 null' '3 4 null' '4 5 null'; do
  i=$((i + 1)); read -r b d a <<<"$h"
  printf '{"t": "2099-01-01T00:00:00Z", "system": "etcd", "cluster_size": 3, "block": %s, "cells_total": 7, "cells_done": %s, "failed": 0, "abort_reason": %s}\n' \
    "$b" "$d" "$a" > "$W/hb.$i"
done
collected=$(watch_all)
check "watchdog: a relaunch that skips finished blocks ends no block (got: ${collected:-none})" \
  test "$collected" = "2 5 "

# CR-26: one BLOCK ABORTED per abort. The runner writes no heartbeat after an
# abort, so polls of one abort all read one "t"; a relaunch's abort has its own.
aborts() {  # aborts <second:abort_reason>...: the BLOCK ABORTED count over those heartbeats
  local i=0 h
  rm -f "$W"/hb.*
  for h in "$@"; do
    i=$((i + 1))
    printf '{"t": "2099-01-01T00:00:%sZ", "system": "etcd", "cluster_size": 3, "block": 1, "cells_total": 9, "cells_done": 2, "failed": 3, "abort_reason": %s}\n' \
      "${h%%:*}" "${h#*:}" > "$W/hb.$i"
  done
  watch_all >/dev/null
  grep -c 'BLOCK ABORTED' "$W/out"
}
n=$(aborts 01:null 02:'"x"' 02:'"x"' 02:'"x"')
check "watchdog: one abort over several polls -> 1 BLOCK ABORTED (got $n)" test "$n" = 1
n=$(aborts 02:'"x"' 03:null 04:'"x"' 04:'"x"')
check "watchdog: abort, running, abort -> 2 BLOCK ABORTED (got $n)" test "$n" = 2
n=$(aborts 02:'"x"' 02:'"x"' 04:'"x"' 04:'"x"')
check "watchdog: a relaunch that aborts between two polls -> 2 BLOCK ABORTED (got $n)" test "$n" = 2

# CR-30: one DISK CHECK FAILED per VM and condition, floor 20 GiB.
printf 'PUBLIC_NODE1=192.0.2.11\nPUBLIC_NODE2=192.0.2.12\n' >> "$W/inv.env"
disks() {  # disks <node1 GiB>:<node2 GiB>...: one poll each; prints the alerts in order
  local i=0 h
  rm -f "$W"/hb.* "$W"/gib.*
  for h in "$@"; do
    i=$((i + 1))
    printf '{"t": "2099-01-01T00:00:00Z", "system": "etcd", "cluster_size": 3, "block": 1, "cells_total": 9, "cells_done": 2, "failed": 0, "abort_reason": null}\n' > "$W/hb.$i"
    echo "${h%:*}" > "$W/gib.192.0.2.11.$i"; echo "${h#*:}" > "$W/gib.192.0.2.12.$i"
  done
  watch_all >/dev/null
  sed -n 's/.* DISK CHECK FAILED — \(LOW\|UNREACHABLE\)[A-Z ]*NODE\([0-9]\).*/\1\2/p' "$W/out" | tr '\n' ' '
}
n=$(disks 5:50 5:50 5:5 5:5)
check "watchdog: a second VM runs low while the first stays low -> 1 alert each (got: $n)" test "$n" = "LOW1 LOW2 "
n=$(disks 5:5 50:5 5:5)
check "watchdog: a VM recovers and falls again while another stays low -> a new alert (got: $n)" \
  test "$n" = "LOW1 LOW2 LOW1 "
n=$(disks -:50 -:50 5:50 5:50)
check "watchdog: a VM that did not answer turns out to be low -> its own alert (got: $n)" test "$n" = "UNREACHABLE1 LOW1 "
n=$(disks 5:50 -:50 5:50)
check "watchdog: no answer is no recovery: low, no answer, low -> 1 low alert (got: $n)" test "$n" = "LOW1 UNREACHABLE1 "
# watch_once.sh on every 4th poll: one push per problem, a new one when it returns.
printf '#!/bin/sh\nn=$(( $(cat "%s/n") - 1 ))\necho "STATUS poll $n"\n[ "$n" = 8 ] && exit 0\necho "ALARM cell-x: 5 of 6"; exit 1\n' "$W" > "$W/scripts/watch_once.sh"; chmod +x "$W/scripts/watch_once.sh"
disks 50:50 50:50 50:50 50:50 50:50 50:50 50:50 50:50 50:50 50:50 50:50 50:50 >/dev/null
n="$(grep -c 'STATUS poll' "$W/out") $(grep -c 'high WATCH.*cell-x: 5 of 6' "$W/out")"
check "watchdog: watch_once on polls 4, 8 and 12, alarm at 4, gone at 8, back at 12 -> 3 looks, 2 alerts (got: $n)" test "$n" = "3 2"
printf '#!/bin/sh\nexit 1\n' > "$W/scripts/disk_guard.sh"
disks 50:50 50:50 50:50 >/dev/null; n=$(grep -c 'DISK CHECK FAILED' "$W/out")
check "watchdog: a disk check that fails and names no VM -> 1 alert (got $n)" test "$n" = 1

# --- bootstrap_loadgen.sh: every node's first boot before node_facts (B2 S5)
# Log-only stub ssh: one line "root@<ip> <command>" per call; it answers java
# and sha256sum and runs nothing here.
B=$T/boot; mkdir -p "$B/bin"
printf 'jar' > "$B/fake.jar"
printf '#!/usr/bin/env bash\necho "${@: -2:1} $(tr "\\n" " " <<<"${!#}")" >> "%s/log"\ncase "${!#}" in\n  *sha256sum*) sha256sum "%s/fake.jar" | cut -d" " -f1 ;;\n  *java*) echo "openjdk version \\"21.0.1\\"" ;;\nesac\nexit 0\n' "$B" "$B" > "$B/bin/ssh"
printf '#!/bin/sh\nexit 0\n' > "$B/bin/scp"
chmod +x "$B/bin/ssh" "$B/bin/scp"
{ for i in 1 2 3; do echo "PUBLIC_NODE$i=192.0.2.1$i"; echo "PRIVATE_NODE$i=10.0.0.1$i"; done
  printf 'PUBLIC_LOADGEN=192.0.2.20\nCONSENSUS_NODE_COUNT=3\nCONSENSUS_NODE_TYPE=compose\n'
  printf 'SSH_KEY=~/.ssh/none\nENVIRONMENT=compose\n'; } > "$B/inv.env"
PATH="$B/bin:$PATH" "$S/bootstrap_loadgen.sh" "$B/inv.env" "$B/fake.jar" > "$B/out" 2>&1
nf=$(grep -n 'node_facts.sh --inventory' "$B/log" | head -1 | cut -d: -f1)
booted=0
for i in 1 2 3; do
  w=$(grep -n "^root@192.0.2.1$i .*fc-ready" "$B/log" | head -1 | cut -d: -f1)
  [ -n "$w" ] && [ -n "$nf" ] && [ "$w" -lt "$nf" ] && booted=$((booted + 1))
done
check "bootstrap: nodes 1-3 finish first boot before node_facts (got $booted of 3)" test "$booted" = 3
# A Paxos leader kill leaves up to 27,000 writes open, one local port each (PILOT_CHANGES C5). While
# the server does not close its side, Linux keeps the port for tcp_fin_timeout (default 60 s), reuse or not.
check "bootstrap: the loadgen, and only it, gets more local ports, from above :9100 and :9400" \
  sh -c "grep '^root@192.0.2.20 .*sysctl' '$B/log' | grep -q 'ip_local_port_range = 10000 65535.*tcp_tw_reuse = 1.*tcp_fin_timeout = 1' \
         && ! grep '^root@192.0.2.1[0-9] .*sysctl' '$B/log'"
sed 's/ENVIRONMENT=compose/ENVIRONMENT=aws/' "$B/inv.env" > "$B/aws.env"; : > "$B/log"
boot_aws() { env "$@" PATH="$B/bin:$PATH" "$S/bootstrap_loadgen.sh" "$B/aws.env" "$B/fake.jar"; }
check "bootstrap aws: needs no token" boot_aws -u HCLOUD_TOKEN
check "bootstrap aws: a token in the shell never reaches a server" \
  sh -c "HCLOUD_TOKEN=secret PATH='$B/bin:$PATH' '$S/bootstrap_loadgen.sh' '$B/aws.env' '$B/fake.jar' && ! grep -q hcloud '$B/log'"

# --- collect.sh: failed attempts kept as evidence, outside results/ --------
# A fake loadgen and obs as folders: stub ssh runs each remote command in
# $T/hosts/<ip> (/root/ mapped there), stub rsync maps root@<ip>:<path> the
# same way and calls the real rsync. Lane C moves a failed attempt's run dir
# to <out>/../failed-attempts/<out name>/<run_id>-<n> (one folder per tree,
# review B-R7 L6).
C=$T/col H=$T/col/hosts; LGD=$H/192.0.2.20 OBD=$H/192.0.2.21
mkdir -p "$C/bin" "$C/rbin" "$OBD"
REAL_RSYNC=$(command -v rsync)
cat > "$C/bin/ssh" <<'STUB'
#!/usr/bin/env bash
ip=${@: -2:1}; ip=${ip#root@}; h=$HOSTS/$ip; cmd=${!#}; cmd=${cmd//\/root\//$h/}
case "$cmd" in
  *admin/tsdb/snapshot*) echo '{"data": {"name": "snap1"}}'; exit 0 ;;
  *"docker cp"*) mkdir -p "$h/prom-snapshot/01ABC" && echo chunk > "$h/prom-snapshot/01ABC/index"; exit 0 ;;
esac
case " ${GONE:-} " in *" $ip "*) echo "ssh: connect to host $ip port 22: Connection timed out" >&2; exit 255 ;; esac
cd "$h" && PATH="$RBIN:$PATH" bash -c "$cmd"
STUB
cat > "$C/bin/rsync" <<'STUB'
#!/usr/bin/env bash
args=()
for a in "$@"; do
  case "$a" in root@*:*) ip=${a#root@}; ip=${ip%%:*}; p=${a#*:}; a=$HOSTS/$ip/${p#/root/} ;; esac
  args+=("$a")
done
exec "$REAL_RSYNC" "${args[@]}"
STUB
printf '#!/bin/sh\n[ "$1" = version ] && echo 29.0\nexit 0\n' > "$C/rbin/docker"
printf '#!/bin/sh\necho "openjdk version \\"21.0.1\\"" >&2\n' > "$C/rbin/java"
chmod +x "$C/bin"/* "$C/rbin"/*
mkrun() {  # mkrun <dir> <status>
  mkdir -p "$1/metrics" "$1/logs"; echo "{\"status\": \"$2\"}" > "$1/manifest.json"
  echo hlog > "$1/latency.hlog"; echo '{}' > "$1/validity.json"; echo t,v > "$1/metrics/node_cpu.csv"; echo log > "$1/logs/client.log"
}
mkrun "$LGD/results/etcd/baseline/size3/etcd-n3-r75-b1" complete
mkrun "$LGD/results/etcd/baseline/size3/etcd-n3-r75-b2" complete
printf 'run_id\tseed\tblock\netcd-n3-r75-b1\t7\t1\netcd-n3-r75-b2\t7\t2\n' > "$LGD/results/plan.tsv"
mkrun "$LGD/failed-attempts/results/etcd-n3-r75-b1-1" failed
mkrun "$LGD/failed-attempts/canary/etcd-n1-r75-b1-1" failed   # another tree's
mkdir -p "$LGD/deploy"; echo "node	ip" > "$LGD/deploy/node_facts.tsv"; echo jar > "$LGD/consensus-bench.jar"
printf 'PUBLIC_LOADGEN=192.0.2.20\nPUBLIC_OBS=192.0.2.21\nCONSENSUS_NODE_COUNT=0\nSSH_KEY=~/.ssh/none\nENVIRONMENT=compose\n' > "$C/inv.env"
collect() {  # collect <dest_root>: prints the archive dir
  HOSTS=$H RBIN=$C/rbin REAL_RSYNC=$REAL_RSYNC PATH="$C/bin:$PATH" "$S/collect.sh" "$C/inv.env" "$1" > "$C/out" 2>&1 \
    && ls -d "$1"/*Z
}
echo '{"etcd": {"3": {"r_max": 1000}}}' > "$LGD/results/rates.json"   # put there by the campaign launch
A1=$(collect "$C/dest1")
check "collect: <out>/rates.json arrives as results/rates.json, inside SHA256SUMS" \
  sh -c "cmp -s '$LGD/results/rates.json' '$A1/results/rates.json' && grep -q ' ./rates.json\$' '$A1/results/SHA256SUMS'"
check "collect: failed-attempts/ beside results/, with its own SHA256SUMS" \
  sh -c "test -s '$A1/failed-attempts/etcd-n3-r75-b1-1/manifest.json' && cd '$A1/failed-attempts' && sha256sum -c --quiet SHA256SUMS"
check "collect: another tree's failed attempts stay out of the archive (L6)" \
  sh -c "test ! -e '$A1/failed-attempts/canary' && test ! -e '$A1/failed-attempts/etcd-n1-r75-b1-1' && ! grep -q 'etcd-n1' '$A1/failed-attempts/SHA256SUMS'"
check "collect: nothing of failed-attempts/ inside results/" \
  sh -c "test -s '$A1/results/SHA256SUMS' && ! grep -q 'failed-attempts\|b1-1' '$A1/results/SHA256SUMS'"
check "verify: SAFE with failed attempts in the archive" sh -c "'$S/verify.sh' '$A1' | tail -1 | grep -qx 'SAFE TO DESTROY'"
mv "$LGD/failed-attempts/results" "$C/fa-aside"
A2=$(collect "$C/dest2")
check "collect: no failed attempt of this tree (another tree's only) -> none in the archive, SAFE" \
  sh -c "test -n '$A2' && test ! -e '$A2/failed-attempts' && '$S/verify.sh' '$A2' | tail -1 | grep -qx 'SAFE TO DESTROY'"
# PLAN 4.1 (fake cloud, 2026-12-17): a loadgen JVM killed during the 20 s
# export wait leaves a run dir with only an empty metrics/; the resume moves
# it to failed-attempts/. No file, so an empty SHA256SUMS: collect must keep
# the attempt and succeed, not fail on "no properly formatted checksum lines".
mkdir -p "$LGD/failed-attempts/results/paxos-n3-r100-b1-1/metrics"
A3=$(collect "$C/dest3")
check "collect: a killed attempt with no files is kept, collect succeeds, SAFE" \
  sh -c "test -n '$A3' && test -d '$A3/failed-attempts/paxos-n3-r100-b1-1/metrics' && '$S/verify.sh' '$A3' | tail -1 | grep -qx 'SAFE TO DESTROY'"
# After the deadline the switch has deleted the nodes; the loadgen and obs live
# one day longer for this collection, so a node that is gone must not stop it.
cp "$C/inv.env" "$C/inv.all"; printf 'PUBLIC_NODE1=192.0.2.11\n' >> "$C/inv.env"; sed -i 's/^CONSENSUS_NODE_COUNT=0/CONSENSUS_NODE_COUNT=1/' "$C/inv.env"
A4=$(GONE=192.0.2.11 collect "$C/dest4")
check "collect: a node that the switch deleted does not stop the collection, SAFE" \
  sh -c "test -n '$A4' && '$S/verify.sh' '$A4' | tail -1 | grep -qx 'SAFE TO DESTROY'"
check "collect: provenance.txt says that the node gave no answer" grep -q '^NODE1 no answer' "$A4/provenance/provenance.txt"
check "collect: the VMs that answer keep their facts" grep -q '^LOADGEN kernel .* docker 29.0' "$A4/provenance/provenance.txt"
# The provider's network limits, the clock and the disk's cache are gone with
# the VMs, and no metric holds them.
printf '#!/bin/sh\necho "     bw_in_allowance_exceeded: 7"; echo "     rx_bytes: 1"\n' > "$C/rbin/ethtool"
printf '#!/bin/sh\necho "Last offset     : +0.000000123 seconds"\n' > "$C/rbin/chronyc"; chmod +x "$C/rbin/ethtool" "$C/rbin/chronyc"
# The type, the zone and the rack group of each VM, its CPU, memory and network settings.
printf '#!/bin/sh\nfor u; do :; done; case "$u" in */api/token) echo tok ;; */instance-type) echo m8id.fake ;; */placement/group-name) echo spread-a ;; *) exit 22 ;; esac\n' > "$C/rbin/curl"
printf '#!/bin/sh\necho "net.ipv4.tcp_fin_timeout = 1"\n' > "$C/rbin/sysctl"; chmod +x "$C/rbin/curl" "$C/rbin/sysctl"
mkdir -p "$H/192.0.2.11"; A6=$(collect "$C/dest6")
check "collect: host_state.txt keeps each node's network limits and clock" \
  sh -c "sed -n '/^== NODE1/,/^== LOADGEN/p;/^== NODE1/,\$p' '$A6/provenance/host_state.txt' | grep -q 'bw_in_allowance_exceeded: 7' && grep -q 'Last offset' '$A6/provenance/host_state.txt' && ! grep -q rx_bytes '$A6/provenance/host_state.txt'"
check "collect: host_state.txt has the type, the rack group and the network settings of a VM" \
  sh -c "grep -qx 'instance-type m8id.fake' '$A6/provenance/host_state.txt' && grep -qx 'placement/group-name spread-a' '$A6/provenance/host_state.txt' && grep -qx 'placement/availability-zone not known' '$A6/provenance/host_state.txt' && grep -q 'tcp_fin_timeout = 1' '$A6/provenance/host_state.txt' && grep -q '^MemTotal' '$A6/provenance/host_state.txt' && grep -q 'cpu0/cpuidle/state0/name:' '$A6/provenance/host_state.txt'"
# A live VM whose Docker is down is not "deleted": it keeps its kernel fact.
printf '#!/bin/sh\necho "Cannot connect to the Docker daemon" >&2; exit 1\n' > "$C/rbin/docker"
mkdir -p "$H/192.0.2.11"; A5=$(collect "$C/dest5")
check "collect: a live VM without Docker is not called deleted, and keeps its kernel" \
  sh -c "grep -q '^NODE1 kernel $(uname -r)' '$A5/provenance/provenance.txt' && grep -q 'NODE1: docker did not answer' '$C/out' && ! grep -q 'no answer' '$A5/provenance/provenance.txt'"
printf '#!/bin/sh\n[ "$1" = version ] && echo 29.0\nexit 0\n' > "$C/rbin/docker"
mv "$C/inv.all" "$C/inv.env"

# --- scripts/aws: nothing is started or deleted when a condition is not met --
AW=$T/aws; mkdir -p "$AW/bin"
printf '#!/bin/sh\necho "$@" >> "%s/tf"\n' "$AW" > "$AW/bin/terraform"
printf '#!/bin/sh\nexit "$SSH_RC"\n' > "$AW/bin/ssh"; chmod +x "$AW/bin"/*   # 255: no answer, 0: a run is found
close() { env SSH_RC="$1" AWS_PROFILE=none INV="$C/inv.env" PATH="$AW/bin:$PATH" "$S/aws/close_session.sh" "$2"; }
check "close_session: a load generator that does not answer -> nothing deleted" refuses 'nothing deleted' close 255 "$A1"
check "close_session: a run that is still going -> nothing deleted" refuses 'nothing deleted' close 0 "$A1"
check "close_session: an archive that is not SAFE -> no destroy" refuses 'NOT SAFE' close 1 "$T/no-such-archive"
check "close_session: terraform was never called in these cases" test ! -e "$AW/tf"
check "deploy: without AWS_PROFILE nothing starts" refuses 'AWS_PROFILE' env -u AWS_PROFILE "$S/aws/deploy.sh"
check "run_plan: a plan without a name for its results is refused" refuses 'Usage' "$S/aws/run_plan.sh" "$T/plan.tsv"
check "capture.py runs directly (executable, shebang)" "$S/aws/capture.py" --selftest

# --- scripts/audit: the values of an archive computed again -------------------
# One small run: the histogram and its percentiles come from docs/examples (a real run),
# the other files are made here. Then one file at a time is damaged.
AU=$T/audit; RUN=$AU/results/etcd/baseline/size1/sample01; mkdir -p "$RUN"/{metrics,logs,events}
cp "$S/../docs/examples/sample-results/etcd/baseline/size1/sample01"/* "$RUN/"
python3 - "$RUN" <<'PY'
import json, os, sys
os.chdir(sys.argv[1])
m = json.load(open("manifest.json"))
m.update(p99_success=8231, p50_all=2273, p99_all=8231, committed=601, timed_out_after_warmup=0, rejected=0, indeterminate=0)
json.dump(m, open("manifest.json", "w"))
commits = [line.split(",") for line in open("throughput.csv").read().split()]
open("outcomes.csv", "w").write("t_off,committed,rejected,indeterminate\n" + "".join(f"{t},{n},0,0\n" for t, n in commits))
open("latency_timedout.hlog", "w").write("0,4,0,HISTFAAAABx42pNpmSzMwMDAyAABzFAaxmey/wBlAQA8yQJ9\n")   # no timed-out write
for name in ("node_cpu", "node_mem_used", "loadgen_cpu", "harness_rate", "harness_inflight", "etcd_is_leader"):
    open(f"metrics/{name}.csv", "w").write("t_unix,series,value\n1784396388,instance=10.0.0.11,1\n")
for name in ("validity.json", "logs/node1.log", "events/10.0.0.11.txt"):
    open(name, "w").write("x\n")
PY
cp -r "$RUN" "$T/audit-good"
damaged() { rm -rf "$RUN"; cp -r "$T/audit-good" "$RUN"; sed -i "$2" "$RUN/$1"; }   # damaged <file> <sed command>
check "audit: recompute.py finds the values of an undamaged run" python3 "$S/audit/recompute.py" "$AU"
damaged manifest.json 's/"p99_success": 8231/"p99_success": 8313/'
check "audit: recompute.py finds a changed percentile" refuses 'DIFF manifest p99_success: 1 compared, 1 different' python3 "$S/audit/recompute.py" "$AU"
damaged throughput.csv 's/^2,100/2,101/'
check "audit: recompute.py finds a changed count" refuses 'DIFF manifest committed: 1 compared, 1 different' python3 "$S/audit/recompute.py" "$AU"
damaged manifest.json ''
check "audit: files_gaps.py accepts a run with all its files" python3 "$S/audit/files_gaps.py" "$AU"
rm "$RUN/latency.csv"
check "audit: files_gaps.py finds a missing file" refuses 'sample01 missing or empty latency.csv' python3 "$S/audit/files_gaps.py" "$AU"
printf 'run_id\tseed\nsample01\t1\nsample02\t1\n' > "$T/audit.tsv"
check "audit: files_gaps.py finds a planned run that is not there" refuses '1 do not: sample02' python3 "$S/audit/files_gaps.py" "$AU" --plan "$T/audit.tsv"
# A CometBFT trial: node 1 is killed at 100.2 s, the others lose it then, the kill command
# returns (the mark) at 100.25 s, and node 2 commits the next block at 100.900 s.
KILL=$T/audit-kill/results/tendermint/leader_kill/size4/kill1; mkdir -p "$KILL"/{logs,events}
echo '100 thesis-tm1 kill' > "$KILL/events/10.0.0.11.txt"
printf 'I[1970-01-01|00:01:40.300] committed state height=8\n' | gzip > "$KILL/logs/thesis-tm1.log.gz"
printf 'I[1970-01-01|00:01:40.100] committed state height=7\nE[1970-01-01|00:01:40.200] Stopping peer err=EOF\nI[1970-01-01|00:01:40.900] committed state height=8\n' | gzip > "$KILL/logs/thesis-tm2.log.gz"
failover() {  # failover <failover_ms of the client>
  echo '{"run_id": "kill1", "system": "tendermint", "scenario": "leader_kill", "started_at": "1970-01-01T00:00:00Z", "fault_injected_at_ms": 100250, "failover_ms": '"$1"'}' > "$KILL/manifest.json"
  python3 "$S/audit/failover_vs_logs.py" "$T/audit-kill"; }
check "audit: failover_vs_logs.py: the client and the logs of the other nodes agree" failover 652
check "audit: failover_vs_logs.py finds a wrong failover time" refuses '0 of 1 trials' failover 752
printf 'I[1970-01-01|00:01:40.900] committed state height=8\n' | gzip > "$KILL/logs/thesis-tm2.log.gz"
check "audit: failover_vs_logs.py: a log without the lost connection is a failure" refuses 'no lost connection' failover 652
check "audit: an archive without runs is a failure, not a pass" refuses 'no runs' python3 "$S/audit/recompute.py" "$T/no-such-archive"
check "audit: check_archive.sh refuses a plan that does not exist" refuses 'no plan' "$S/audit/check_archive.sh" "$AU" "$T/no-such-plan"

# --- ship_images.sh: one image, two stores -----------------------------------
# On a fresh Docker 29 (containerd image store) `docker image inspect` shows
# the manifest digest (ffff...), on an upgraded one the config digest. The
# image in the `docker save` stream is the same, so shipping must pass.
SI=$T/ship; mkdir -p "$SI/bin" "$SI/img"
printf '[{"Config":"blobs/sha256/abc123"}]' > "$SI/img/manifest.json"
cat > "$SI/bin/docker" <<STUB
#!/usr/bin/env bash
case "\$1" in
  image) echo "sha256:ffff" ;;
  save)  tar -C "$SI/img" -c manifest.json ;;
  load)  cat >/dev/null ;;
esac
STUB
cat > "$SI/bin/ssh" <<'STUB'
#!/usr/bin/env bash
while [[ $1 != root@* ]]; do shift; done; shift
exec bash -c "$*" # like ssh: all words after the host are one command
STUB
chmod +x "$SI/bin/"*
check "ship_images: passes when inspect shows a manifest digest (fresh Docker 29)" \
  env PATH="$SI/bin:$PATH" "$S/ship_images.sh" "$T/awspf.env"

[ "$fails" -eq 0 ] && echo "all ops cases pass" || { echo "$fails case(s) failed"; exit 1; }
