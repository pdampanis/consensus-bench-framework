#!/usr/bin/env bash
# test_check_alignment.sh — step 0 of check_alignment.sh (goldens vs
# .goldens.sha256) on a scratch copy: the lock must list exactly the files in
# the goldens folder, with matching sums. Steps 1-3 fail in the scratch copy
# (no thesis, no corpus); only step 0's verdict is checked. No Docker.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
G=harness/src/test/resources/goldens

fails=0
step0() {  # step0 <name> <expect: OK|FAIL>
  local out
  out=$(cd "$T/repo" && bash scripts/check_alignment.sh 2>&1 | sed -n '/=== 0/,/=== 1/p')
  if { [ "$2" = OK ] && grep -q '^goldens: OK$' <<<"$out"; } ||
     { [ "$2" = FAIL ] && ! grep -q '^goldens: OK$' <<<"$out"; }; then
    echo "ok    $1"
  else
    echo "FAIL  $1 (expected $2)"; sed 's/^/      /' <<<"$out"; fails=$((fails + 1))
  fi
}
fresh() {
  rm -rf "$T/repo"; mkdir -p "$T/repo/scripts" "$T/repo/$G"
  cp "$HERE/check_alignment.sh" "$T/repo/scripts/"
  printf 'a\n' > "$T/repo/$G/a.txt"; printf 'b\n' > "$T/repo/$G/b.txt"
  (cd "$T/repo" && sha256sum $G/*.txt > .goldens.sha256)
}

fresh;                                             step0 "lock matches the goldens" OK
fresh; printf 'x\n' >> "$T/repo/$G/a.txt";         step0 "a changed golden" FAIL
fresh; printf 'c\n' > "$T/repo/$G/c.txt";          step0 "a new golden missing from the lock" FAIL
fresh; rm "$T/repo/$G/b.txt";                      step0 "a deleted golden still in the lock" FAIL

[ "$fails" -eq 0 ] && echo "all check_alignment step 0 cases pass" || exit 1
