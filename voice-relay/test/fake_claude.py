#!/usr/bin/env python3
"""Fake "claude" executable for testing voice-relay. Never calls the real claude CLI.

app/claude_runner.py runs CLAUDE_BIN with asyncio.create_subprocess_exec and feeds the
prompt on stdin. This prints one line of JSON on stdout, shaped exactly like the real
`claude -p --output-format json` does: {"result": "..."}.

Role is told apart by the --allowedTools value: if it contains "Write", it's the
worker Claude call; otherwise (including an empty string) it's the intake call.

Never touches a real filesystem path from the host. Responses come only from files
named by environment variables:
- FAKE_INTAKE_RESPONSE_FILE: a file containing the decision JSON (dict) to return for
  the intake role.
- FAKE_WORKER_RESPONSE_FILE: a file containing the plain-text result to return for the
  worker role.
- FAKE_CLAUDE_LOG: a file to append one JSON line to per call ({ts, role, argv,
  prompt}), so a test can check what was actually called.
- FAKE_WORKER_SLEEP_SECONDS: if set, the worker role sleeps this long before
  responding, so a test can exercise what happens when the relay's wait for an
  answer runs out.
"""
import datetime
import json
import os
import sys
import time


def _append_log(role: str, argv: list[str], prompt: str) -> None:
    log_path = os.environ.get("FAKE_CLAUDE_LOG")
    if not log_path:
        return
    entry = {
        "ts": datetime.datetime.now().isoformat(),
        "role": role,
        "argv": argv,
        "prompt": prompt,
    }
    with open(log_path, "a", encoding="utf-8") as f:
        f.write(json.dumps(entry) + "\n")


def _detect_role(argv: list[str]) -> str:
    if "--allowedTools" in argv:
        idx = argv.index("--allowedTools")
        if idx + 1 < len(argv) and "Write" in argv[idx + 1]:
            return "worker"
    return "intake"


def main() -> int:
    argv = sys.argv[1:]
    prompt = sys.stdin.read()
    role = _detect_role(argv)
    _append_log(role, argv, prompt)

    if role == "intake":
        resp_path = os.environ.get("FAKE_INTAKE_RESPONSE_FILE")
        decision = {
            "workspace": "",
            "action": "new",
            "prompt": prompt,
            "askBoss": "",
        }
        if resp_path and os.path.exists(resp_path):
            with open(resp_path, "r", encoding="utf-8") as f:
                decision = json.load(f)
        result_text = json.dumps(decision)
    else:
        sleep_seconds = os.environ.get("FAKE_WORKER_SLEEP_SECONDS")
        if sleep_seconds:
            time.sleep(float(sleep_seconds))
        resp_path = os.environ.get("FAKE_WORKER_RESPONSE_FILE")
        result_text = "This is a fake worker result.\nSPOKEN: Done, nothing to report."
        if resp_path and os.path.exists(resp_path):
            with open(resp_path, "r", encoding="utf-8") as f:
                result_text = f.read()

    wrapper = {"result": result_text, "total_cost_usd": 0.0}
    sys.stdout.write(json.dumps(wrapper))
    sys.stdout.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
