#!/usr/bin/env bash
# Shared helpers for phonebox-permission.sh / phonebox-continued.sh. Meant to be sourced only.

LOG_DIR="${PHONEBOX_APPROVE_LOG_DIR:-$HOME/.local/state/phonebox-claude-approve}"
LOG_FILE="${LOG_DIR}/$(date +%Y%m).log"
mkdir -p "$LOG_DIR" 2>/dev/null

log_line() {
    # args: event tool_name result elapsed
    local ts
    ts="$(date -Iseconds)"
    printf '%s event=%s tool_name=%s result=%s elapsed=%ss\n' "$ts" "$1" "$2" "$3" "$4" 2>/dev/null >> "$LOG_FILE"
}

elapsed_since() {
    local start end
    start="$1"
    end=$(date +%s.%N)
    awk -v s="$start" -v e="$end" 'BEGIN { printf "%.2f", e - s }'
}

# Command lines of up to 4 ancestor processes, one per line. Prints nothing if /proc isn't available.
# Tests redefine this function to fake ancestor command lines without a real /proc.
phonebox_ancestor_cmdlines() {
    local pid="${PPID:-}" depth=0
    while [ -n "$pid" ] && [ "$pid" != "1" ] && [ "$depth" -lt 4 ]; do
        if [ -r "/proc/$pid/cmdline" ]; then
            tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null
            printf '\n'
        fi
        pid="$(awk '{print $4}' "/proc/$pid/stat" 2>/dev/null)"
        depth=$((depth + 1))
    done
}

# True (0) if an ancestor is claude -p / claude --print (a one-shot headless run).
phonebox_is_print_mode() {
    local line
    while IFS= read -r line; do
        if printf '%s' "$line" | grep -qE '(^|[ /])claude( |$)' \
            && printf '%s' "$line" | grep -qE '(^| )(-p|--print)( |$)'; then
            return 0
        fi
    done < <(phonebox_ancestor_cmdlines)
    return 1
}

# True (0) if there's a controlling terminal. PHONEBOX_APPROVE_FORCE_TTY=1 skips this check and
# always returns true. Tests redefine this function to fake the presence of /dev/tty either way.
phonebox_has_tty() {
    if [ "${PHONEBOX_APPROVE_FORCE_TTY:-}" = "1" ]; then
        return 0
    fi
    { : < /dev/tty; } 2>/dev/null
}

# Returns true (0) and leaves a reason in REASON if the request should be skipped, else 1.
# Only forwards approvals from a human sitting at a terminal or VS Code session; anything that
# looks automated (a worker, claude -p, a cron job) or whose origin can't be confirmed is skipped
# by default rather than sent to the phone.
phonebox_should_skip() {
    REASON=""
    if [ "${PHONEBOX_APPROVE_DISABLE:-}" = "1" ]; then
        REASON="disabled"
        return 0
    fi
    if [ -n "${HANNUNE_WORKER_LOGDIR:-}" ] || [ -n "${HANNUNE_WORKER_TEMP:-}" ] || [ -n "${HANNUNE_WORKER_NAME:-}" ]; then
        REASON="worker"
        return 0
    fi
    if phonebox_is_print_mode; then
        REASON="print_mode"
        return 0
    fi
    if phonebox_has_tty; then
        return 1
    fi
    # No /dev/tty doesn't necessarily mean no human: the VS Code extension's Claude Code session
    # attaches its child process without a terminal, but sets this fixed, non-spoofable env var
    # (a worker running under VS Code still gets the same value, but the worker check above
    # already filters those out first).
    if [ "${CLAUDE_CODE_ENTRYPOINT:-}" = "claude-vscode" ]; then
        return 1
    fi
    REASON="no_tty"
    return 0
}
