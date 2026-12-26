import json
import os
import sys

RELAY_PORT = int(os.environ.get("RELAY_PORT", "8787"))

AGENT_SAY_URL = os.environ.get(
    "AGENT_SAY_URL", "http://127.0.0.1:8765/api/voicechat/say"
)
# Where a task button's or typed-chat's answer is pushed once it's ready (see
# agent_client.push_chat_say and Program.cs's POST /api/chat/say).
AGENT_CHAT_SAY_URL = os.environ.get(
    "AGENT_CHAT_SAY_URL", "http://127.0.0.1:8765/api/chat/say"
)

CLAUDE_BIN = os.environ.get("CLAUDE_BIN", "claude")
INTAKE_WORKSPACE = os.environ.get("INTAKE_WORKSPACE", os.getcwd())
WORKER_TIMEOUT_SECONDS = int(os.environ.get("RELAY_WORKER_TIMEOUT_SECONDS", "1800"))

PROD_STATE_DIR = os.environ.get("RELAY_PROD_STATE_DIR", "/data/state")
VOICE_RELAY_TEST = os.environ.get("VOICE_RELAY_TEST", "0") == "1"

STATE_DIR = os.environ.get("RELAY_STATE_DIR", PROD_STATE_DIR)
VOICE_SESSIONS_FILE = os.path.join(STATE_DIR, "voice-sessions.json")
TASKS_FILE = os.path.join(STATE_DIR, "tasks.jsonl")
PENDING_QUESTION_FILE = os.path.join(STATE_DIR, "pending-question.json")
PENDING_QUESTION_TTL_MINUTES = int(os.environ.get("RELAY_PENDING_QUESTION_TTL_MINUTES", "30"))

SAY_QUEUE_FILE = os.path.join(STATE_DIR, "say-queue.json")
SAY_RETRY_INTERVAL_SECONDS = float(os.environ.get("RELAY_SAY_RETRY_INTERVAL_SECONDS", "5"))
SAY_MAX_RETRIES = int(os.environ.get("RELAY_SAY_MAX_RETRIES", "20"))

# Same queue/retry shape as the say queue above, but for task-button and typed-chat
# answers (POST /api/chat/say on the agent instead of /api/voicechat/say).
CHAT_SAY_QUEUE_FILE = os.path.join(STATE_DIR, "chat-say-queue.json")

# Typed chat's file attachments (app/chat_attachments.py): kept under STATE_DIR, not a
# configured workspace — attachments are prompt material, never something the folder
# picker or a workspace listing can reach.
CHAT_ATTACH_DIR = os.path.join(STATE_DIR, "chat-attachments")
CHAT_ATTACH_MAX_BYTES = int(os.environ.get("RELAY_CHAT_ATTACH_MAX_BYTES", str(100 * 1024 * 1024)))


def _block_test_against_prod_state():
    """Refuse to start if VOICE_RELAY_TEST=1 but STATE_DIR is the production state dir
    (or inside it). This is the guard against a test run accidentally driving real,
    billable Claude sessions."""
    if not VOICE_RELAY_TEST:
        return
    prod_real = os.path.realpath(PROD_STATE_DIR)
    state_real = os.path.realpath(STATE_DIR)
    if state_real == prod_real or state_real.startswith(prod_real + os.sep):
        sys.stderr.write(
            "voice-relay refuses to start: VOICE_RELAY_TEST=1 but "
            f"STATE_DIR ({STATE_DIR} -> {state_real}) is the production state dir "
            f"({PROD_STATE_DIR} -> {prod_real}) or inside it.\n"
        )
        sys.exit(1)


_block_test_against_prod_state()

LOG_DIR = os.environ.get("RELAY_LOG_DIR", "/data/logs")

RELAY_WEBHOOK_URL = os.environ.get("RELAY_WEBHOOK_URL", "")

AUTH_KEYWORDS = [
    "please run /login",
    "/login",
    "authentication_error",
    "invalid api key",
    "please log in",
    "credit balance is too low",
]

CONFIG_FILE = os.environ.get("RELAY_CONFIG_FILE", "config.json")


def _load_config_file() -> dict:
    if not os.path.isfile(CONFIG_FILE):
        return {}
    with open(CONFIG_FILE, "r", encoding="utf-8") as f:
        return json.load(f)


_raw_config = _load_config_file()

# Workspaces this relay may dispatch work to, as [{"path": "...", "label": "..."}].
WORKSPACES: list[dict] = _raw_config.get("workspaces", [])

WORKSPACE_LABELS: dict[str, str] = {
    w["path"].rstrip("/"): w.get("label", "") for w in WORKSPACES if w.get("path")
}

# Optional overrides for the phrase-detection pattern lists, keyed exactly like the
# defaults in branch_detect.py / question_detect.py. Anything not present in the
# config file keeps the built-in default.
BRANCH_PATTERNS: dict = _raw_config.get("branchPatterns", {})
QUESTION_SUFFIXES_OVERRIDE: list[str] | None = _raw_config.get("questionSuffixes")
