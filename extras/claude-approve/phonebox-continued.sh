#!/usr/bin/env bash
# Claude Code PostToolUse hook wrapper: withdraws the phone's approval card once the user has
# already answered from the terminal. Reads hook JSON on stdin, writes nothing to stdout, always
# exits 0.
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/phonebox-common.sh"

START_EPOCH=$(date +%s.%N)

INPUT="$(cat)"

TOOL_NAME="$(printf '%s' "$INPUT" | jq -r '.tool_name // "unknown"' 2>/dev/null)"
if [ -z "$TOOL_NAME" ]; then
    TOOL_NAME="unknown"
fi

if phonebox_should_skip; then
    log_line "$REASON" "$TOOL_NAME" "none" "$(elapsed_since "$START_EPOCH")"
    exit 0
fi

PORT="${PHONEBOX_AGENT_PORT:-8765}"
URL="http://127.0.0.1:${PORT}/api/hooks/claude/continued"

printf '%s' "$INPUT" | curl -sS --noproxy 127.0.0.1 --max-time 5 -X POST "$URL" -H 'Content-Type: application/json' --data-binary @- >/dev/null 2>&1

log_line "continued" "$TOOL_NAME" "none" "$(elapsed_since "$START_EPOCH")"

exit 0
