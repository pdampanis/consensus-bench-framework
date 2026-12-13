#!/usr/bin/env bash
# install.sh — makes git use the versioned hooks in scripts/hooks for this
# clone (all its worktrees). Undo: git config --unset core.hooksPath
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
git config core.hooksPath scripts/hooks
echo "core.hooksPath = $(git config core.hooksPath)"
