#!/usr/bin/env python3
"""End-to-end test of POST /relay/say for the "task" branch, using test/fake_claude.py
instead of the real claude CLI and a throwaway state dir. No network call reaches
anything outside this process except the (deliberately unreachable) AGENT_SAY_URL,
whose failure is expected and harmless (the say queue just keeps the item queued)."""
import json
import os
import tempfile
import time
import unittest

_tmp_dir = tempfile.mkdtemp(prefix="voice-relay-itest-")
_state_dir = os.path.join(_tmp_dir, "state")
_intake_workspace = os.path.join(_tmp_dir, "workspace")
os.makedirs(_intake_workspace, exist_ok=True)

_worker_response_path = os.path.join(_tmp_dir, "worker_response.txt")
with open(_worker_response_path, "w", encoding="utf-8") as f:
    f.write("Added the feature and ran the tests.\nSPOKEN: All done, tests pass.")

_intake_response_path = os.path.join(_tmp_dir, "intake_response.json")
with open(_intake_response_path, "w", encoding="utf-8") as f:
    json.dump(
        {
            "workspace": _intake_workspace,
            "action": "new",
            "prompt": "add the feature",
            "askBoss": "",
        },
        f,
    )

os.environ["RELAY_STATE_DIR"] = _state_dir
os.environ["RELAY_LOG_DIR"] = os.path.join(_tmp_dir, "logs")
os.environ["INTAKE_WORKSPACE"] = _intake_workspace
os.environ["CLAUDE_BIN"] = os.path.join(os.path.dirname(__file__), "fake_claude.py")
os.environ["FAKE_WORKER_RESPONSE_FILE"] = _worker_response_path
os.environ["FAKE_INTAKE_RESPONSE_FILE"] = _intake_response_path
os.environ["AGENT_SAY_URL"] = "http://127.0.0.1:1/unreachable"  # deliberately unreachable
os.environ["RELAY_WORKER_TIMEOUT_SECONDS"] = "30"

from fastapi.testclient import TestClient  # noqa: E402

from app.main import app  # noqa: E402
from app import state  # noqa: E402


class RelaySayTaskBranchTest(unittest.TestCase):
    def test_task_branch_runs_the_pipeline(self):
        with TestClient(app) as client:
            resp = client.post("/relay/say", json={"text": "please add a login page"})
            self.assertEqual(resp.status_code, 200)
            body = resp.json()
            self.assertEqual(body["ack"], "Okay, I'm on it.")
            self.assertEqual(body["ackKey"], "relay.ack.none")
            self.assertTrue(body["taskId"])

            # the pipeline runs as a background task; give it a moment to finish
            deadline = time.monotonic() + 10
            events = []
            while time.monotonic() < deadline:
                events = [
                    ev for ev in state.read_all_task_events() if ev["taskId"] == body["taskId"]
                ]
                if any(ev["status"] == "done" for ev in events):
                    break
                time.sleep(0.1)
            self.assertTrue(any(ev["status"] == "done" for ev in events), events)
            done_event = next(ev for ev in events if ev["status"] == "done")
            self.assertEqual(done_event["say"], "All done, tests pass.")

    def test_progress_branch_has_no_ack_key(self):
        with TestClient(app) as client:
            resp = client.post("/relay/say", json={"text": "how's it going"})
            self.assertEqual(resp.status_code, 200)
            body = resp.json()
            self.assertNotIn("ackKey", body)

    def test_raw_branch_has_no_ack_key(self):
        with TestClient(app) as client:
            resp = client.post("/relay/say", json={"text": "read that back"})
            self.assertEqual(resp.status_code, 200)
            body = resp.json()
            self.assertNotIn("ackKey", body)

    def test_healthz(self):
        with TestClient(app) as client:
            resp = client.get("/healthz")
            self.assertEqual(resp.status_code, 200)
            self.assertEqual(resp.json(), {"ok": True})


if __name__ == "__main__":
    unittest.main()
