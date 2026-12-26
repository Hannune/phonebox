# voice-relay

A small relay server that lets you talk to Claude Code from your phone, through the
PhoneBox app and agent in this repository, and hear the result read back to you.

The phone's speech-to-text transcript is sent here. This relay decides which of your
local coding workspaces the request is about (using a short-lived Claude call with no
tools, called the "intake" call), hands the actual work to a second Claude call in
that workspace (the "worker" call, with normal file tools), and pushes a short spoken
summary back to the PhoneBox agent, which the phone reads aloud.

There is no local language model in this version: all decisions are made either by
plain pattern matching or by calling Claude Code itself.

## What you need

- [Claude Code](https://docs.claude.com/claude-code) installed and logged in on the
  machine that will run this relay (your `~/.claude` and `~/.claude.json` are mounted
  into the container so it can reuse that login).
- Docker and Docker Compose.
- The PhoneBox agent (`agent/`) running on the same machine, with its voice chat relay
  URL pointed at this service (see "Phone/agent setup" below).

## Setup

1. Copy the example files and edit them:

   ```bash
   cd voice-relay
   cp config.example.json config.json
   cp .env.example .env
   ```

2. In `config.json`, list the folders you want to be able to say things like "in my
   app, add a login page" about. Each entry needs an absolute path (as seen *inside
   the container*, see below) and a short spoken label:

   ```json
   {
     "workspaces": [
       { "path": "/workspaces/my-app", "label": "my app" }
     ]
   }
   ```

   The optional `progressPatterns`, `newRequestPatterns`, `rawWithWordPatterns`,
   `rawWithoutWordPatterns` and `questionSuffixes` keys let you override the built-in
   phrase lists used to detect progress checks, "read that back to me" requests, and
   follow-up questions — see `app/branch_detect.py` and `app/question_detect.py` for
   the defaults they replace.

3. In `.env`, set `WORKSPACES_HOST_DIR` to the folder on your host machine that
   contains the workspaces above (it gets mounted at `INTAKE_WORKSPACE`, e.g.
   `/workspaces`, so the paths in `config.json` must live under there). Set
   `CLAUDE_HOME_DIR` and `CLAUDE_JSON_FILE` to your real `~/.claude` and
   `~/.claude.json` (absolute paths — compose does not expand `~`). Set `RELAY_UID` /
   `RELAY_GID` to your own user's ids so mounted files aren't written as root.

4. Build and start it:

   ```bash
   docker compose up -d --build
   curl http://127.0.0.1:8787/healthz
   ```

## Phone / agent setup

There's no field for this in the agent's settings screen — edit the agent's
`config.json` directly and add a `voiceChat` object with a `relayUrl` key set to this
service's address, e.g.:

```json
"voiceChat": { "relayUrl": "http://127.0.0.1:8787" }
```

(the agent appends `/relay/say` itself — see `agent/PhoneBox.Agent/VoiceChatRelay.cs`).
Don't set `voiceChat.enabled` alongside it — that switch is for talking directly to a
local language model instead, and only adds an extra button to the phone's widget; it's
not needed for the relay. The agent picks up `config.json` changes automatically within
a second or so, no restart required. See the root [README](../README.md#voice-chat-talk-to-claude-code-hear-the-answer)
for `config.json`'s path on each OS and for adding the **Voice chat** widget to a page
(it isn't on any page by default).

This address is loopback-only by design: the agent never exposes it to the phone or
over the network, so the relay only needs to be reachable from the same machine the
agent runs on.

Also set `voiceChat.relayTimeoutSeconds` to `36` in the same agent `config.json`
(default is 15s, too short): this relay can hold `/relay/say` open for up to 25
seconds waiting for a real answer, so the agent's own wait for the relay needs enough
headroom past that.

```json
"voiceChat": { "relayUrl": "http://127.0.0.1:8787", "relayTimeoutSeconds": 36 }
```

Set `AGENT_SAY_URL` in `.env` to the agent's own `/api/voicechat/say` endpoint (default
`http://127.0.0.1:8765/api/voicechat/say`, 8765 being the agent's own default port).
Set `AGENT_CHAT_SAY_URL` the same way for the agent's `/api/chat/say` endpoint (default
`http://127.0.0.1:8765/api/chat/say`) — that's the one used by task buttons and typed
chat (see below), not by voice chat.

## Task buttons and the chat folder picker

**This runs commands on your own computer, chosen from your phone.** A task button's
"sentence to run" and anything typed into chat both become a Claude Code prompt that
runs with normal file tools in whichever workspace folder you picked — the same way
the worker Claude call for voice chat does. Only enable it on a workspace you're
comfortable letting your phone trigger work in, and only list workspaces in
`config.json` that you'd be fine with Claude Code editing unattended.

Task buttons (the agent's `/api/tasks/run`) and typed chat (`/api/chat`) both reuse
the `workspaces` list from `config.json` (the same one the voice path's folder-picker
chat uses, step 2 above) through `GET /relay/task` and `GET /relay/chat`'s shared
`workspaces.allowed_root_for` check: a workspace path that isn't itself one of the
configured folders, or a subfolder of one, is refused outright — nothing runs, and the
phone gets back one fixed, friendly sentence saying so. The phone's folder picker
(`GET /chat/workspaces` on the agent, `GET /workspaces/list` here) only ever lists
folders from that same configured set, so there's no free-text path field to guess at
on the phone side either; if `config.json` has no `workspaces` yet, the picker tells
you that instead of showing an empty, unexplained list.

If you don't want either feature reachable at all, simply leave `workspaces` empty (or
unset) in `config.json` — every task-button run and every chat message is then refused
before anything executes, regardless of what folder a request claims.

## Endpoints

- `GET /healthz` — `{"ok": true}`.
- `POST /relay/say` — the main endpoint. Body: `{"text": "...", "sttEngine": "...",
  "ttsEngine": "...", "phoneTs": "..."}` (only `text` is required). Response:
  `{"ack": "<English sentence>", "taskId": "<uuid>", "raw": "<only present for the
  "read that back" branch>"}`. There is never an `ackKey` — the phone always just
  speaks `ack` as-is, so there's exactly one spoken answer per utterance either way:
  - A short request ("how's it going?", "read that back to me") is answered
    immediately: `ack` (and `raw`, for "read that back") carries the one and only
    spoken answer.
  - Anything else starts a task (the intake call, then the worker Claude call) in the
    background, and the request is held open for up to `RELAY_SAY_WAIT_SECONDS` (25s)
    waiting for it to finish. If it finishes in time, `ack` carries the real answer
    directly, and nothing is pushed. If it's still running when the wait runs out,
    `ack` carries one fixed placeholder sentence ("Still working on it. I'll tell you
    when it's done.") instead, and the real answer is pushed exactly once, later, to
    the agent's `/api/voicechat/say` (see `AGENT_SAY_URL`) once the task finishes. The
    two delivery paths (the still-open response, and the later push) are mutually
    exclusive for a given `taskId` — whichever one the answer goes out through, the
    other one never also fires, even if the wait times out at (almost) the same
    moment the task finishes.
- `POST /relay/test-say` — pushes a `say` directly to the agent without running the
  pipeline, for testing that leg in isolation. Body: `{"say": "...", "raw": "...",
  "kind": "done", "taskId": "test"}`.
- `GET /workspaces/list?path=...` — the folder picker behind task buttons' and typed
  chat's "choose a folder" button. No `path` lists the configured workspace roots
  (`config.json`'s `workspaces`); a `path` lists that folder's own subfolders. A path
  outside every configured root gets back no items — the phone never learns whether it
  even exists.
- `POST /relay/task` — runs a task button. Body: `{"text": "...", "workspace": "...",
  "taskKey": "..."}`. Refuses immediately (no Claude call, nothing runs) if `workspace`
  isn't one of the configured workspaces or a subfolder of one; otherwise acks right
  away (`{"ack": "Working on it.", "taskId": "..."}`) and pushes the result later to
  the agent's `/api/chat/say` (see `AGENT_CHAT_SAY_URL`).
- `POST /relay/chat` — typed chat. Body: `{"text": "...", "engine": "claude", "workspace":
  "...", "requestId": "...", "newSession": false, "attachmentIds": [...]}`. Same
  workspace check and ack/push pattern as `/relay/task`; `engine` values other than
  `"claude"` get a clean "not supported yet" ack instead of running anything.

## How a result becomes speech

The worker Claude call's prompt ends with an instruction (see
`SPOKEN_INSTRUCTION` in `app/claude_runner.py`) asking it to end its reply with a line
starting with `SPOKEN:` followed by one or two short, plain-English sentences meant to
be heard, not read. The relay extracts that line (the last one, if there's more than
one) and sends it as the spoken summary; everything else in the reply is kept as `raw`
for later display, but never read aloud. If the worker didn't include a `SPOKEN:` line,
the relay falls back to the first couple of sentences of its reply.

## Testing

Unit tests use only the standard library's `unittest` and a fake `claude` executable
(`test/fake_claude.py`) that never calls the real CLI. Each test file sets its own
environment variables at import time, so run them one at a time rather than through
test discovery (module-level config state would otherwise leak between files):

```bash
cd voice-relay
for f in test/test_*.py; do PYTHONPATH=. python3 "$f" || break; done
```

`test/fake_claude.py` tells the intake role apart from the worker role by whether
`--allowedTools` contains `"Write"` (only the worker call gets file tools). Point
`CLAUDE_BIN` at it and set `FAKE_INTAKE_RESPONSE_FILE` / `FAKE_WORKER_RESPONSE_FILE` to
JSON/text files with the responses you want it to return, and `FAKE_CLAUDE_LOG` to a
file it should append each call's arguments and prompt to.

## Test isolation

Setting `VOICE_RELAY_TEST=1` makes the relay refuse to start (`app/config.py` calls
`sys.exit(1)` at import time) if `RELAY_STATE_DIR` is the same as, or inside,
`RELAY_PROD_STATE_DIR`. This exists so a test run can never resume a real, billable
voice session by accident. Before calling the real Claude CLI, the relay also checks
that the production state directory's path string never ended up inside the intake or
worker prompt (`app/claude_runner.py`'s `_check_prompt_for_prod_leak`); if it has, the
call is skipped and logged instead of made.

A resumed session (`action: "continue"` from the intake decision) is only honored if
its `sessionId` is already in `state/voice-sessions.json` — a session is only added
there once a worker call for it has actually succeeded, so a typo'd or stale id is
rejected rather than resumed.

## Limitations

- No local language model and no cloud LLM beyond Claude Code itself — the one
  placeholder sentence used when a task runs past the wait is fixed English text, and
  the spoken summary otherwise comes entirely from the worker Claude's own `SPOKEN:`
  line.
- The phrase-detection rules (progress checks, "read that back", follow-up questions)
  are plain regular expressions tuned for English. They won't recognize other
  languages or phrasings not in `config.json`'s pattern lists.
- Everything runs as a single process with file-based state (JSON/JSONL under
  `RELAY_STATE_DIR`); there's no database and no support for multiple relay instances
  sharing state.
- The intake Claude call gets no file tools at all (`--allowedTools ""`), so it can
  only decide between the workspaces listed in `config.json` — it can't discover new
  ones by looking at the filesystem.
