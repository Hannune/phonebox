#!/usr/bin/env bash
# Claude Code PermissionRequest hook wrapper: forwards the request to the PhoneBox agent.
# Reads hook JSON on stdin, writes a decision JSON (or nothing) to stdout. Always exits 0.
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/phonebox-common.sh"

START_EPOCH=$(date +%s.%N)
HOOK_PID=$$

INPUT="$(cat)"

# Measure the transcript file's size as early as possible: a tool_use can be written either
# before this request (observed) or after it (per Claude Code's own docs: transcript_path
# writes are async and can lag) — to not miss whatever was already in the file when we measure,
# this has to happen before any time is spent on the skip check, port lookup, etc. below.
TRANSCRIPT_PATH="$(printf '%s' "$INPUT" | jq -r '.transcript_path // empty' 2>/dev/null)"
TRANSCRIPT_BASE=0
if [ -n "$TRANSCRIPT_PATH" ] && [ -r "$TRANSCRIPT_PATH" ]; then
    TRANSCRIPT_BASE="$(stat -c%s "$TRANSCRIPT_PATH" 2>/dev/null || echo 0)"
fi

TOOL_NAME="$(printf '%s' "$INPUT" | jq -r '.tool_name // "unknown"' 2>/dev/null)"
if [ -z "$TOOL_NAME" ]; then
    TOOL_NAME="unknown"
fi

if phonebox_should_skip; then
    log_line "$REASON" "$TOOL_NAME" "none" "$(elapsed_since "$START_EPOCH")"
    exit 0
fi

PORT="${PHONEBOX_AGENT_PORT:-8765}"
# The agent's own approval wait defaults to unlimited (0) if you leave it unset. This hook and
# curl can't literally wait forever (a Node-based hook has a hard ceiling around 24.8 days), so
# this defaults to 7 days instead. If you raise this, also raise this hook's own timeout in
# settings.json, so Claude Code's own hook timeout doesn't cut it off first.
TIMEOUT="${PHONEBOX_APPROVE_TIMEOUT:-604800}"
URL="http://127.0.0.1:${PORT}/api/hooks/claude/permission"

# If the agent is briefly restarting and curl can't even connect (exit 7), the same request is
# resent a few seconds later — the terminal isn't blocked in the meantime either way (per the
# canUseTool docs, whichever side answers first without waiting for the hook to return wins).
# Any other curl failure (no response, SSL, etc.) means the agent itself didn't answer alive, so
# it isn't retried.
RETRY_SEC="${PHONEBOX_APPROVE_RETRY_SEC:-3}"

# Response temp folder (700): passing a large request (e.g. a Write tool call) as a bash -c
# "argument" hits "Argument list too long" (exit 126) somewhere around 128KB and never even
# starts (reproduced with a 200KB payload). The request body is written to a file here instead,
# and curl sends it with --data-binary @file (reading a file has no such limit, and it never
# shows up in `ps` either).
mkdir -p "${TMPDIR:-/tmp}" 2>/dev/null
RESP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/phonebox-permission-resp.XXXXXX")"
chmod 700 "$RESP_DIR" 2>/dev/null
RESP_FILE="$RESP_DIR/response"
STATUS_FILE="$RESP_DIR/status"
INPUT_FILE="$RESP_DIR/input.json"
printf '%s' "$INPUT" > "$INPUT_FILE"

# ---------------------------------------------------------------------------------------------
# Noticing, on our own, that the PC side has already answered: adding Interrupt and
# PostToolUseFailure hooks to ~/.claude/settings.json directly isn't an option in every setup, so
# this hook does the detection itself. A background curl runs while, roughly once a second, this
# loop looks directly for evidence that the terminal/VS Code side has already decided:
#   1) tool_result: a deny, failure, or completion gets written to the transcript file as the
#      result of this same tool_use.
#   2) A Bash child process: once allowed (even for a long-running command), it starts running as
#      claude's own direct child. The real child's command line is either the full
#      `/bin/bash -c '<bootstrap> && eval '"'"'<command>'"'"' && pwd -P ...'` shape (when short
#      enough) or just `eval "...${__CLAUDE_CC_COMMAND_TEXT?}"`, with the real text sitting in
#      that process's environ instead (observed directly). Re-interpreting the child's text
#      (through bash, eval, source) would actually execute whatever follows the closing quote
#      (reproduced), so this does the opposite: it builds a string that wraps the *original*
#      command the same way Claude itself does, and only checks whether that exact string
#      appears, verbatim, inside the child's cmdline+environ (including the case where a leading
#      `cd` was prepended, matching only the exact observed shape).
#   3) The claude process itself is gone (the conversation ended).
# If more than one matching command is running at once (more than one unfinished tool_use for the
# same command in the transcript), the card is left alone rather than guessed at.
# ---------------------------------------------------------------------------------------------

TOOL_INPUT_RAW="$(printf '%s' "$INPUT" | jq -c '.tool_input // {}' 2>/dev/null)"
[ -z "$TOOL_INPUT_RAW" ] && TOOL_INPUT_RAW="{}"
PB_BASH_CMD=""
if [ "$TOOL_NAME" = "Bash" ]; then
    PB_BASH_CMD="$(printf '%s' "$TOOL_INPUT_RAW" | jq -r '.command // empty' 2>/dev/null)"
fi
PB_CWD="$(printf '%s' "$INPUT" | jq -r '.cwd // empty' 2>/dev/null)"

# Pulled out into a function so tests can redefine it without a real /proc.
phonebox_watch_find_claude_pid() {
    local pid="${PPID:-}" depth=0
    while [ -n "$pid" ] && [ "$pid" != "1" ] && [ "$depth" -lt 6 ]; do
        if [ -r "/proc/$pid/cmdline" ]; then
            local cmd
            cmd="$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)"
            if printf '%s' "$cmd" | grep -qE '(^|/)claude( |$)'; then
                printf '%s' "$pid"
                return 0
            fi
        fi
        pid="$(awk '{print $4}' "/proc/$pid/stat" 2>/dev/null)"
        depth=$((depth + 1))
    done
    return 1
}

# The direct children of a given pid, one per line. Reads /proc/<pid>/task/<pid>/children in one
# shot instead of scanning every process on the system (measured: a full scan takes ~14.6s vs. a
# few ms this way).
phonebox_watch_direct_children() {
    local parent="$1"
    [ -n "$parent" ] || return 0
    tr ' ' '\n' < "/proc/$parent/task/$parent/children" 2>/dev/null | grep -v '^$'
}

# True (0) if claude is still alive.
phonebox_watch_claude_alive() {
    [ -n "$1" ] && kill -0 "$1" 2>/dev/null
}

# The given pid's cmdline+environ (if present), joined with a space (covers the indirect-text
# case too).
phonebox_watch_pid_haystack() {
    local pid="$1" cmdline
    cmdline="$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)"
    case "$cmdline" in
        *__CLAUDE_CC_COMMAND_TEXT*)
            # The environ value itself can contain real newlines (a multi-line command), so
            # splitting with tr '\0' '\n' would cut the value apart at those newlines. awk with a
            # NUL record separator pulls out that one variable's value whole instead.
            local env_text
            env_text="$(awk 'BEGIN{RS="\0"} index($0,"__CLAUDE_CC_COMMAND_TEXT=")==1{print; exit}' "/proc/$pid/environ" 2>/dev/null)"
            printf '%s %s' "$cmdline" "${env_text#__CLAUDE_CC_COMMAND_TEXT=}"
            ;;
        *)
            printf '%s' "$cmdline"
            ;;
    esac
}

# Builds a string that wraps the original command the same way Claude's own direct-execution
# path does (' becomes '"'"'). Re-interpreting a string through bash/eval/source would actually
# run whatever follows a closing quote (reproduced), so this instead wraps our own copy of the
# command the same way, purely as text, and only ever compares strings — nothing here executes.
phonebox_watch_escape_squote() {
    printf '%s' "${1//\'/\'\"\'\"\'}"
}

# Among the parent's direct children that weren't already there before (not in the "before"
# list), finds the ones whose cmdline+environ text contains "eval '<wrapped original command>'"
# verbatim (or, if cwd differs, the "cd <cwd>\n<command>" variant, matching only the exact
# observed shape) — not a substring match of something else. Exactly one match returns that pid;
# two or more returns "AMBIGUOUS" (which one is ours can't be told, so it's left alone); zero
# returns nothing. If Claude wraps the command some other way (extra $ or backtick escaping,
# say), this simply won't recognize it and keeps waiting instead.
phonebox_watch_new_child_matches() {
    local parent="$1" before="$2" needle_cmd="$3" cwd="${4:-}" pid hay esc m1 m2 before_sp hit_count=0 hit_pid=""
    [ -n "$parent" ] && [ -n "$needle_cmd" ] || return 0
    esc="$(phonebox_watch_escape_squote "$needle_cmd")"
    m1=" eval '${esc}'"
    m2=""
    if [ -n "$cwd" ]; then
        m2=" eval '$(phonebox_watch_escape_squote "cd ${cwd}
${needle_cmd}")'"
    fi
    before_sp="$(printf '%s' "$before" | tr '\n' ' ')"
    while IFS= read -r pid; do
        [ -n "$pid" ] || continue
        case " $before_sp " in
            *" $pid "*) continue ;;
        esac
        hay="$(phonebox_watch_pid_haystack "$pid")"
        [ -n "$hay" ] || continue
        case "$hay" in
            *"$m1"*)
                hit_count=$((hit_count + 1)); hit_pid="$pid" ;;
            *)
                if [ -n "$m2" ]; then
                    case "$hay" in
                        *"$m2"*) hit_count=$((hit_count + 1)); hit_pid="$pid" ;;
                    esac
                fi
                ;;
        esac
    done < <(phonebox_watch_direct_children "$parent")
    if [ "$hit_count" -gt 1 ]; then
        printf 'AMBIGUOUS\n'
    elif [ "$hit_count" = "1" ]; then
        printf '%s\n' "$hit_pid"
    fi
}

# Feeds only the complete lines in the transcript file's (base, base+len] range to jq in one
# call, looking for our own tool_use and its tool_result.
# input_canon_file: the tool_input text (can be large, e.g. a Write call) hits the same
# "Argument list too long" limit as a jq --argjson argument, so it's passed as a file and read
# back with --slurpfile instead.
# When known_id is empty: is_lookback=1 (the very first look, before the request) excludes any
# tool_use that already has its own tool_result within that same range (so an earlier, already-
# finished instance of the same command isn't mistaken for this one). is_lookback=0 (a fresh
# range after the request, while polling) does the opposite: if there's exactly one tool_use and
# its result is in that same range, that alone is treated as TOOL_RESULT (handles the case where
# a tool_use is written late enough to land in the same one-second window as its own result —
# without this, it would otherwise be excluded as "already finished" and never be found at all,
# which is what let a PC-side deny leave the card stuck up). Two or more candidates: wait for
# both (AMBIGUOUS). Returns one line of "TOOL_USE <id>" / "TOOL_RESULT" / "AMBIGUOUS" (or empty),
# then a second line with the new SCAN_POS (byte offset, relative to base, of how far the
# complete lines read so far reach).
phonebox_watch_scan_transcript() {
    local path="$1" base="$2" tool="$3" input_canon_file="$4" known_id="$5" is_lookback="${6:-0}"
    local size chunk consumed=0
    [ -n "$path" ] && [ -r "$path" ] || { printf '\n%s\n' "$base"; return 0; }
    size="$(stat -c%s "$path" 2>/dev/null || echo "$base")"
    if [ "$size" -le "$base" ]; then
        printf '\n%s\n' "$base"
        return 0
    fi
    chunk="$(tail -c "+$((base + 1))" "$path" 2>/dev/null)"
    local lastbyte complete_part
    # $(...) always strips a trailing newline, so the chunk alone can't tell whether it ends on a
    # full line (checking that way would make even the last complete line look "not finished
    # yet" every time, and it would get missed — observed). The file's actual last byte is
    # checked separately instead.
    lastbyte="$(tail -c1 "$path" 2>/dev/null)"
    if [ -z "$lastbyte" ]; then
        complete_part="$chunk"
        consumed=$((size - base))
    else
        # The last line may still be half-written: cut it off and look at it again next time.
        complete_part="${chunk%$'\n'*}"
        if [ "$complete_part" = "$chunk" ]; then
            # No newline at all: nothing complete to read this time.
            printf '\n%s\n' "$base"
            return 0
        fi
        # Count bytes, not characters (${#}): multi-byte characters make the two differ
        # (observed: 48 bytes measured as 34 characters), which would make the next read start
        # at the wrong offset or skip ahead. wc -c counts bytes regardless of locale.
        consumed=$(( $(printf '%s' "$complete_part" | wc -c) + 1 ))
    fi

    # Even if one line is corrupted (e.g. the read started mid-line and cut off the first line,
    # observed), the rest are still read: jq -R reads each line as raw text and fromjson? parses
    # each one independently, silently skipping just the broken line (feeding the whole chunk to
    # jq as one JSON stream instead stops at the first broken value and misses everything,
    # observed).
    local result
    result="$(printf '%s\n' "$complete_part" | jq -R -r --arg tool "$tool" --slurpfile input_canon_arr "$input_canon_file" --arg known "$known_id" '
        def sortkeys: walk(if type=="object" then to_entries|sort_by(.key)|from_entries else . end);
        ($input_canon_arr[0]) as $input_canon |
        (fromjson? // empty) as $line |
        ($line.message.content // [])[]? |
        if .type=="tool_use" and .name==$tool and ((.input // {})|sortkeys)==($input_canon|sortkeys) then
            "TOOL_USE\t" + .id
        elif .type=="tool_result" then
            "TOOL_RESULT\t" + (.tool_use_id // "")
        else empty end
    ' 2>/dev/null)"

    local found_ids="" result_ids=""
    while IFS=$'\t' read -r kind id; do
        [ -n "$kind" ] || continue
        case "$kind" in
            TOOL_USE)
                case " $found_ids " in
                    *" $id "*) ;;
                    *) found_ids="$found_ids $id" ;;
                esac
                ;;
            TOOL_RESULT)
                case " $result_ids " in
                    *" $id "*) ;;
                    *) result_ids="$result_ids $id" ;;
                esac
                ;;
        esac
    done <<< "$result"

    local new_base=$((base + consumed))
    if [ -n "$known_id" ]; then
        case " $result_ids " in
            *" $known_id "*) printf 'TOOL_RESULT\n%s\n' "$new_base"; return 0 ;;
        esac
        printf '\n%s\n' "$new_base"
        return 0
    fi

    # No known_id yet: live_ids = tool_use entries in this range that don't have a result yet.
    local live_ids="" id
    for id in $found_ids; do
        case " $result_ids " in
            *" $id "*) ;;
            *) live_ids="$live_ids $id" ;;
        esac
    done
    local live_count found_count
    live_count=$(printf '%s' "$live_ids" | wc -w)
    found_count=$(printf '%s' "$found_ids" | wc -w)
    if [ "$is_lookback" != "1" ] && [ "$found_count" = "1" ] && [ "$live_count" = "0" ]; then
        # A fresh range after the request: exactly one tool_use, and its result is in the same
        # range too — this is our own request, written late and finished right away. Only
        # applied outside of lookback (looking back before the request) to avoid reintroducing
        # the original bug.
        printf 'TOOL_RESULT\n%s\n' "$new_base"
    elif [ "$live_count" -gt 1 ]; then
        printf 'AMBIGUOUS\n%s\n' "$new_base"
    elif [ "$live_count" = "1" ]; then
        printf 'TOOL_USE%s\n%s\n' "${live_ids# }" "$new_base"
    else
        printf '\n%s\n' "$new_base"
    fi
}

CLAUDE_PID="$(phonebox_watch_find_claude_pid || true)"
EXISTING_CHILDREN=""
if [ -n "$PB_BASH_CMD" ] && [ -n "$CLAUDE_PID" ]; then
    EXISTING_CHILDREN="$(phonebox_watch_direct_children "$CLAUDE_PID")"
fi
TOOL_INPUT_CANON="$(printf '%s' "$TOOL_INPUT_RAW" | jq -c '.' 2>/dev/null)"
[ -z "$TOOL_INPUT_CANON" ] && TOOL_INPUT_CANON="{}"
# jq --argjson hits the same argument-length limit: written to a file and read back with
# --slurpfile instead.
TOOL_INPUT_CANON_FILE="$RESP_DIR/tool_input_canon.json"
printf '%s' "$TOOL_INPUT_CANON" > "$TOOL_INPUT_CANON_FILE"

# A tool_use may already have been written before TRANSCRIPT_BASE was measured (observed): that
# already-present part gets one look-back pass (over the most recent LOOKBACK bytes) to find our
# own tool_use. From then on SCAN_POS only moves forward (resuming from where it last left off),
# so a large file is never read from the start again on every poll.
FOUND_TOOL_USE_ID=""
SCAN_POS="$TRANSCRIPT_BASE"
# If, even before the request, there were already two or more unfinished tool_use entries for
# the same command (lookback returns AMBIGUOUS), the transcript alone can never say which one is
# ours — and that stays true for every later poll too — so this hook disables withdrawal
# (conditions 1 and 2) entirely and waits only for curl's actual response (a request that was
# never answered is never withdrawn).
DISABLE_WATCH=0
if [ -n "$TRANSCRIPT_PATH" ] && [ "$TRANSCRIPT_BASE" -gt 0 ]; then
    LOOKBACK=200000
    LOOKBACK_START=$(( TRANSCRIPT_BASE > LOOKBACK ? TRANSCRIPT_BASE - LOOKBACK : 0 ))
    INITIAL_SCAN="$(phonebox_watch_scan_transcript "$TRANSCRIPT_PATH" "$LOOKBACK_START" "$TOOL_NAME" "$TOOL_INPUT_CANON_FILE" "" 1)"
    INITIAL_LINE1="$(printf '%s' "$INITIAL_SCAN" | sed -n '1p')"
    case "$INITIAL_LINE1" in
        TOOL_USE*) FOUND_TOOL_USE_ID="${INITIAL_LINE1#TOOL_USE}" ;;
        AMBIGUOUS) DISABLE_WATCH=1 ;;
    esac
    # The lookback range doesn't move SCAN_POS forward (that range predates the request and will
    # never need to be looked at again): SCAN_POS stays at TRANSCRIPT_BASE, so later polling only
    # looks at new content after base.
fi

DEADLINE=$(( $(date +%s) + TIMEOUT ))

# curl and its retry loop run in their own independent session. That background process itself
# periodically checks whether HOOK_PID (this hook) is still alive (not relying on a signal being
# delivered), so if the hook is cut off by either SIGTERM or SIGKILL, curl is killed and the
# background process exits within a few seconds (without this, an orphaned curl would leave a
# ghost card on the phone). If cut off this way, the background process also removes RESP_DIR
# itself (if the hook is cut off, the foreground never reaches its own cleanup).
export -f log_line
export LOG_FILE
setsid bash -c '
    INPUT_FILE="$1" URL="$2" DEADLINE="$3" RETRY_SEC="$4" RESP_FILE="$5" STATUS_FILE="$6" TOOL_NAME="$7" START_EPOCH="$8" HOOK_PID="$9" RESP_DIR="${10}"
    CURL_STATUS=1 RETRIES=0
    while :; do
        if ! kill -0 "$HOOK_PID" 2>/dev/null; then rm -rf "$RESP_DIR" 2>/dev/null; exit 0; fi
        REMAINING=$(( DEADLINE - $(date +%s) ))
        if [ "$REMAINING" -le 0 ]; then CURL_STATUS=28; break; fi
        RESPONSE_TMP="$(mktemp "$RESP_DIR/curl-out.XXXXXX")"
        # Launching with ( curl ...; ) and (bracket) makes dollar-bang the subshell itself, with
        # curl as its child; killing the subshell does not kill curl, which is left orphaned
        # (reproduced with both SIGTERM and SIGKILL: curl and its server connection were both
        # still there 6 seconds later). curl is launched directly in the background without the
        # parentheses instead, so dollar-bang is curl itself, and its exit status is picked up
        # right away with wait (no status file needed for this part).
        curl -sS --noproxy 127.0.0.1 --max-time "$REMAINING" -X POST "$URL" -H "Content-Type: application/json" --data-binary @"$INPUT_FILE" > "$RESPONSE_TMP" 2>/dev/null &
        CURL_PID=$!
        while kill -0 "$CURL_PID" 2>/dev/null; do
            if ! kill -0 "$HOOK_PID" 2>/dev/null; then
                kill -TERM "$CURL_PID" 2>/dev/null
                sleep 0.2
                kill -KILL "$CURL_PID" 2>/dev/null
                rm -f "$RESPONSE_TMP"
                rm -rf "$RESP_DIR" 2>/dev/null
                exit 0
            fi
            sleep 0.2
        done
        wait "$CURL_PID" 2>/dev/null
        CURL_STATUS=$?
        RESPONSE="$(cat "$RESPONSE_TMP" 2>/dev/null)"
        rm -f "$RESPONSE_TMP"
        if [ "$CURL_STATUS" -ne 7 ]; then break; fi
        RETRIES=$((RETRIES + 1))
        log_line "connect_retry" "$TOOL_NAME" "retry_$RETRIES" "$(awk -v s="$START_EPOCH" -v e="$(date +%s.%N)" "BEGIN { printf \"%.2f\", e - s }")"
        sleep "$RETRY_SEC"
    done
    printf "%s" "$RESPONSE" > "$RESP_FILE"
    printf "%s" "$CURL_STATUS" > "$STATUS_FILE"
' _ "$INPUT_FILE" "$URL" "$DEADLINE" "$RETRY_SEC" "$RESP_FILE" "$STATUS_FILE" "$TOOL_NAME" "$START_EPOCH" "$HOOK_PID" "$RESP_DIR" &
CURL_BG_PID=$!

WITHDRAW_REASON=""
while kill -0 "$CURL_BG_PID" 2>/dev/null; do
    sleep 1

    if [ -n "$CLAUDE_PID" ] && ! phonebox_watch_claude_alive "$CLAUDE_PID"; then
        WITHDRAW_REASON="claude_gone"
        break
    fi

    if [ "$DISABLE_WATCH" = "1" ]; then
        continue
    fi

    TRANSCRIPT_AMBIGUOUS=0
    if [ -n "$TRANSCRIPT_PATH" ]; then
        SCAN_OUT="$(phonebox_watch_scan_transcript "$TRANSCRIPT_PATH" "$SCAN_POS" "$TOOL_NAME" "$TOOL_INPUT_CANON_FILE" "$FOUND_TOOL_USE_ID" 0)"
        SCAN_LINE1="$(printf '%s' "$SCAN_OUT" | sed -n '1p')"
        SCAN_POS="$(printf '%s' "$SCAN_OUT" | sed -n '2p')"
        case "$SCAN_LINE1" in
            TOOL_RESULT)
                WITHDRAW_REASON="tool_result"
                break
                ;;
            TOOL_USE*)
                [ -z "$FOUND_TOOL_USE_ID" ] && FOUND_TOOL_USE_ID="${SCAN_LINE1#TOOL_USE}"
                ;;
            AMBIGUOUS)
                # known_id still isn't set (our own tool_use hasn't been found yet) and a second
                # unfinished tool_use for the same command has now shown up: which one is ours
                # can never be known from here on (that earlier range won't be looked at again),
                # so withdrawal is disabled for the same reason as the lookback-AMBIGUOUS case
                # above.
                TRANSCRIPT_AMBIGUOUS=1
                DISABLE_WATCH=1
                ;;
        esac
    fi

    if [ -n "$PB_BASH_CMD" ] && [ -n "$CLAUDE_PID" ] && [ "$TRANSCRIPT_AMBIGUOUS" = "0" ]; then
        CHILD_RESULT="$(phonebox_watch_new_child_matches "$CLAUDE_PID" "$EXISTING_CHILDREN" "$PB_BASH_CMD" "$PB_CWD")"
        case "$CHILD_RESULT" in
            AMBIGUOUS) : ;; # two or more matching commands showed up: not certain, so keep waiting
            "") : ;;
            *)
                WITHDRAW_REASON="bash_started"
                break
                ;;
        esac
    fi
done

if [ -n "$WITHDRAW_REASON" ]; then
    # Cuts off the whole background curl group (setsid made it its own session, so the pid is
    # also the pgid).
    kill -TERM -- -"$CURL_BG_PID" 2>/dev/null
    wait "$CURL_BG_PID" 2>/dev/null
    rm -rf "$RESP_DIR" 2>/dev/null
    log_line "pc_answered" "$TOOL_NAME" "$WITHDRAW_REASON" "$(elapsed_since "$START_EPOCH")"
    exit 0
fi

wait "$CURL_BG_PID" 2>/dev/null
CURL_STATUS="$(cat "$STATUS_FILE" 2>/dev/null)"
[ -z "$CURL_STATUS" ] && CURL_STATUS=1
RESPONSE="$(cat "$RESP_FILE" 2>/dev/null)"
rm -rf "$RESP_DIR" 2>/dev/null

if [ "$CURL_STATUS" != "0" ]; then
    log_line "connect_fail" "$TOOL_NAME" "error" "$(elapsed_since "$START_EPOCH")"
    exit 0
fi

if [ -z "$RESPONSE" ]; then
    log_line "sent" "$TOOL_NAME" "no_answer" "$(elapsed_since "$START_EPOCH")"
    exit 0
fi

IS_PERMISSION_REQUEST=0
if command -v jq >/dev/null 2>&1; then
    EVENT_NAME="$(printf '%s' "$RESPONSE" | jq -r '.hookSpecificOutput.hookEventName // empty' 2>/dev/null)"
    if [ "$EVENT_NAME" = "PermissionRequest" ]; then
        IS_PERMISSION_REQUEST=1
    fi
else
    if printf '%s' "$RESPONSE" | grep -q "PermissionRequest"; then
        IS_PERMISSION_REQUEST=1
    fi
fi

if [ "$IS_PERMISSION_REQUEST" = "1" ]; then
    printf '%s' "$RESPONSE"
    DECISION="$(printf '%s' "$RESPONSE" | jq -r '.hookSpecificOutput.decision.behavior // "none"' 2>/dev/null)"
    if [ -z "$DECISION" ]; then
        DECISION="none"
    fi
    log_line "sent" "$TOOL_NAME" "$DECISION" "$(elapsed_since "$START_EPOCH")"
else
    log_line "sent" "$TOOL_NAME" "no_permission_event" "$(elapsed_since "$START_EPOCH")"
fi

exit 0
