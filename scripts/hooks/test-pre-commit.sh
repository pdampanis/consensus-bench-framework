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
echo s > infra/id_ed25519;     git add infra;       commit refuse "an extensionless id_* key"
echo s > id_rsa;               git add id_rsa;      commit refuse "an id_rsa key"
echo s > infra/id_test.pub;    git add infra;       commit pass   "a .pub key"
echo s > server.key;           git add server.key;  commit refuse "a .key file"
echo s > infra/terraform.tfvars; git add infra;     commit refuse "a .tfvars file"
echo s > infra/x.tfvars.json;  git add infra;       commit refuse "a .tfvars.json file"
echo s > hcloud.token;         git add hcloud.token; commit refuse "a token file"
echo s > deploy/api_token.txt; git add deploy;      commit refuse "a file named *token*"
# Built with printf so that this script holds no key armor line itself.
printf -- '-----BEGIN %s PRIVATE KEY-----\nb3Bl\n' OPENSSH > notes.txt; git add notes.txt
                                                    commit refuse "a staged line with a private key armor"
printf -- '-----BEGIN %sPRIVATE KEY-----\nMIIE\n' '' >> "$G/../x.properties"; git add harness
                                                    commit refuse "a PKCS#8 private key in another file"
{ printf -- '-----BEGIN %s PRIVATE KEY-----\n' RSA; seq 200000; } > big.txt; git add big.txt
                                                    commit refuse "a private key at the top of a large diff"
echo "the private key stays in ~/.ssh" > notes.txt; git add notes.txt
                                                    commit pass   "prose about a private key"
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
