#!/usr/bin/env bash
# Checks staged source files without validating a different worktree snapshot.

set -euo pipefail

script_dir="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
readonly script_dir
repo_root="$(CDPATH='' cd -- "$script_dir/.." && pwd)"
readonly repo_root
cd -- "$repo_root"

if [[ -z "$(git diff --cached --name-only)" ]]; then
  exit 0
fi
if ! git diff --quiet || [[ -n "$(git ls-files --others --exclude-standard)" ]]; then
  printf '%s\n' 'Stage or remove all changes before committing; checks run against the staged snapshot.' >&2
  exit 1
fi

git diff --cached --check
go_files=()
shell_files=()
format_files=()
eslint_files=()
python_files=()
while IFS= read -r -d '' file; do
  case "$file" in *.module.css.d.ts) continue ;; esac
  case "$file" in
  *.go) go_files+=("$file") ;;
  *.sh | scripts/hooks/*) shell_files+=("$file") ;;
  internal/gatewayfrontend/index.html | internal/gatewayfrontend/src/*.css | internal/gatewayfrontend/src/*.ts | internal/gatewayfrontend/src/*.tsx | internal/gatewayfrontend/tsconfig.json | web/src/*.css | web/src/*.ts | web/src/*.tsx | web/tests/*.ts | web/tests/*.tsx)
    format_files+=("$file")
    case "$file" in *.ts | *.tsx) eslint_files+=("$file") ;; esac
    ;;
  eslint.config.js | package.json | .github/workflows/*.yml)
    format_files+=("$file")
    ;;
  scripts/*.mjs)
    format_files+=("$file")
    eslint_files+=("$file")
    ;;
  *.py) python_files+=("$file") ;;
  esac
done < <(git diff --cached --name-only --diff-filter=ACMR -z)

if ((${#go_files[@]} > 0)); then
  gofmt_diff="$(gofmt -d "${go_files[@]}")"
  if [[ -n "$gofmt_diff" ]]; then
    printf '%s\n' 'Go files need gofmt:' "$gofmt_diff" >&2
    exit 1
  fi
fi
if ((${#shell_files[@]} > 0)); then
  shfmt_output="$(go tool shfmt -l "${shell_files[@]}")"
  if [[ -n "$shfmt_output" ]]; then
    printf '%s\n' 'Shell files need shfmt.' >&2
    exit 1
  fi
fi
if ((${#format_files[@]} > 0)); then
  pnpm exec prettier --check --log-level warn -- "${format_files[@]}"
fi
if ((${#eslint_files[@]} > 0)); then
  pnpm exec eslint --max-warnings 0 -- "${eslint_files[@]}"
fi
if ((${#python_files[@]} > 0)); then
  uv run --locked ruff check --quiet -- "${python_files[@]}"
  uv run --locked ruff format --check --quiet -- "${python_files[@]}"
fi

uv run --locked python scripts/lint_binaries.py
uv run --locked python scripts/update_agents_file_index.py --check
