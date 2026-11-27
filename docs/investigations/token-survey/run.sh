#!/usr/bin/env bash
# Reproduce the token survey: collect -> attribute -> report.
# Reads ~/.claude/projects, ~/.codex/sessions, ~/.nido/runs, ~/.nido/core (read-only).
# UNTIL fixes the window, so a re-run over unchanged stores prints the same tables.
set -euo pipefail
cd "$(dirname "$0")"
UNTIL="${UNTIL:-2026-11-27T00:00:00Z}"
DATA="${DATA:-.data}"
python3 collect.py --out "$DATA" --until "$UNTIL"
python3 collect_diffs.py --data "$DATA"
python3 attribute.py --data "$DATA"
python3 report.py --data "$DATA" --until "$UNTIL" --out ../2026-11-27-token-survey.md
