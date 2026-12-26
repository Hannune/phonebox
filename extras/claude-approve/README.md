# Claude Code approval hooks (optional, outside the app)

The agent already has a built-in "Install hook" button (see its hook settings screen) that wires
a `PermissionRequest` hook into `~/.claude/settings.json` for you, and that alone is enough to get
approval requests on the phone. The two scripts here are an optional add-on used in one
particular setup, not something every reader needs.

What they add on top of the built-in hook:
- **Faster card withdrawal.** The built-in hook only finds out that the PC side already answered
  once Claude Code's own `PostToolUse`/`Stop` events fire — for a long-running allowed command,
  that is only after the command finishes. `phonebox-permission.sh` instead watches, roughly once
  a second, for direct evidence (the transcript file, or the command's own child process starting)
  that the terminal or VS Code already decided, and withdraws the card right away.
- **No hard timeout.** It defaults to waiting up to 7 days for an answer (configurable), instead
  of giving up after a short window.

## What is here
- `phonebox-permission.sh` — the `PermissionRequest` hook. Forwards the request to the agent and
  prints its decision back to Claude Code.
- `phonebox-continued.sh` — a `PostToolUse` hook. A lighter fallback signal for the agent to also
  withdraw a card once a tool call has finished, independent of the watching `phonebox-permission.sh`
  already does on its own.
- `phonebox-common.sh` — shared helpers both of the above source; not a hook by itself.

## Enabling
Both scripts only ever send a request when they are reasonably sure a human is at a terminal or
in a VS Code session (see `phonebox_should_skip` in `phonebox-common.sh`); anything that looks
automated (a headless `claude -p`/`--print` run, no controlling terminal and no VS Code, or an
env var you set yourself) is skipped.

Add this to `~/.claude/settings.json` (merge with whatever is already in `hooks`, and adjust the
paths to wherever you copied this folder):

```json
{
  "hooks": {
    "PermissionRequest": [
      {
        "hooks": [
          { "type": "command", "command": "/path/to/extras/claude-approve/phonebox-permission.sh", "timeout": 604810 }
        ]
      }
    ],
    "PostToolUse": [
      {
        "hooks": [
          { "type": "command", "command": "/path/to/extras/claude-approve/phonebox-continued.sh", "timeout": 10 }
        ]
      }
    ]
  }
}
```

The `PermissionRequest` hook's own `timeout` has to be at or above `PHONEBOX_APPROVE_TIMEOUT`
(default 604800 seconds / 7 days) plus a little slack, or Claude Code itself will cut the hook off
first.

## Using this together with the app's own "Install hook" button
If you also click the agent's built-in "Install hook" button, both that command and
`phonebox-permission.sh` end up registered as separate `PermissionRequest` hook entries, so a
single approval prompt can briefly show up as two near-identical cards on the phone instead of
one. This is not harmful: the agent clears every pending card for a tool call together once any
one of them is answered or withdrawn, so the duplicate disappears along with the real one. Still,
for a clean single-card experience, use one or the other rather than both — this folder's scripts
if you want faster withdrawal and no timeout, or the built-in button alone if you would rather not
add anything outside the app.

## Environment variables
| Variable | Default | What it does |
| --- | --- | --- |
| `PHONEBOX_AGENT_PORT` | `8765` | Port the agent listens on. |
| `PHONEBOX_APPROVE_TIMEOUT` | `604800` (7 days) | How long `phonebox-permission.sh` itself will wait for a phone answer. |
| `PHONEBOX_APPROVE_RETRY_SEC` | `3` | Delay before retrying after the agent briefly refuses a connection (e.g. restarting). |
| `PHONEBOX_APPROVE_DISABLE` | unset | Set to `1` to make both scripts skip every request without sending anything. |
| `PHONEBOX_APPROVE_FORCE_TTY` | unset | Set to `1` to skip the terminal-detection check (mainly for testing). |
| `PHONEBOX_APPROVE_LOG_DIR` | `$HOME/.local/state/phonebox-claude-approve` | Where the monthly log file (`YYYYMM.log`) is written. |

## Requirements
`bash`, `jq`, and `curl` on `PATH`. Linux/`/proc`-based process inspection only — the
child-process and liveness checks in `phonebox-permission.sh` do nothing useful on macOS or
Windows (the script still runs and still forwards requests; it just will not notice a PC answer
any faster than the agent's own built-in hook would).
