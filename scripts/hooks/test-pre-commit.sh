#!/usr/bin/env bash
# test-pre-commit.sh — runs scripts/hooks/pre-commit through a real
# `git commit` in a throwaway repository. It never touches this clone.
#
# Usage: scripts/hooks/test-pre-commit.sh
set -euo pipefail

HOOKS=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d); ERR=$(mktemp)
trap 'rm -rf "$T" "$ERR"' EXIT
cd "$T"
git init -q
G=harness/src/test/resources/goldens
mkdir -p "$G" infra deploy
echo "golden a" > "$G/a.txt"
echo "golden b" > "$G/b.txt"
sha256sum "$G"/*.txt > .goldens.sha256
git add -A

fails=0
commit() {  # commit <expect: pass|refuse> <name> [env assignments...]
  local expect=$1 name=$2; shift 2
  if env "$@" git -c core.hooksPath="$HOOKS" -c user.name=t -c user.email=t@t \
       commit -q -m "$name" >/dev/null 2>"$ERR"; then got=pass; else got=refuse; fi
  # A refusal counts only when the hook says why (not a crash).
  [ "$got" = refuse ] && ! grep -q '^\[pre-commit\] REFUSED' "$ERR" && got=crash
  if [ "$got" = "$expect" ]; then
    msg=$(sed -n 's/^\[pre-commit\] REFUSED: //p' "$ERR" | head -1)
    echo "ok    $name ($got${msg:+: $msg})"
  else
    echo "FAIL  $name: expected $expect, got $got"; sed 's/^/      /' "$ERR"; fails=$((fails + 1))
  fi
  git reset -q --hard HEAD 2>/dev/null || true
  git clean -qfdx && mkdir -p infra deploy
}

commit pass   "initial commit that adds the lock" ALLOW_GOLDEN_UPDATE=1
echo x > notes.txt;            git add notes.txt;   commit pass   "unrelated file"
echo s > infra/terraform.tfstate; git add -f infra; commit refuse "a .tfstate file"
echo s > infra/terraform.tfstate.backup; git add -f infra; commit refuse "a .tfstate.backup file"
echo s > deploy/.env;          git add -f deploy;   commit refuse "a .env file"
echo s > id.pem;               git add id.pem;      commit refuse "a .pem file"
printf '!' >> "$G/a.txt";      git add "$G";        commit refuse "a one-byte golden change"
grep -q 'update .goldens.sha256 in the same commit.*ALLOW_GOLDEN_UPDATE=1' "$ERR" \
  && echo "ok    the refusal says how to change a golden" \
  || { echo "FAIL  the refusal does not say how to change a golden"; fails=$((fails + 1)); }
printf '!' >> "$G/a.txt";      git add "$G";        commit refuse "golden change, ALLOW set, lock not updated" ALLOW_GOLDEN_UPDATE=1
printf '!' >> "$G/a.txt";      sha256sum "$G"/*.txt > .goldens.sha256; git add -A
                                                    commit refuse "golden change, lock updated, ALLOW not set"
printf '!' >> "$G/a.txt";      sha256sum "$G"/*.txt > .goldens.sha256; git add -A
                                                    commit pass   "golden change, lock updated, ALLOW set" ALLOW_GOLDEN_UPDATE=1
echo c > "$G/c.txt";           git add "$G";        commit refuse "new golden missing from the lock" ALLOW_GOLDEN_UPDATE=1
git rm -q "$G/b.txt";                               commit refuse "deleted golden still in the lock" ALLOW_GOLDEN_UPDATE=1

[ "$fails" -eq 0 ] && echo "all pre-commit cases pass" || { echo "$fails case(s) failed"; exit 1; }
