#!/usr/bin/env python3
"""End-to-end test of POST /relay/task, POST /relay/chat and GET /workspaces/list,
using test/fake_claude.py instead of the real claude CLI and a throwaway state dir.
No network call reaches anything outside this process except the (deliberately
unreachable) AGENT_CHAT_SAY_URL, whose failure is expected and harmless (the chat-say
queue just keeps the item queued)."""
import json
import os
import tempfile
import time
import unittest

_tmp_dir = tempfile.mkdtemp(prefix="voice-relay-itest-")
_state_dir = os.path.join(_tmp_dir, "state")
_workspace = os.path.join(_tmp_dir, "my-app")
os.makedirs(_workspace, exist_ok=True)
os.makedirs(os.path.join(_workspace, "src"), exist_ok=True)
os.makedirs(os.path.join(_workspace, ".git"), exist_ok=True)

_worker_response_path = os.path.join(_tmp_dir, "worker_response.txt")
with open(_worker_response_path, "w", encoding="utf-8") as f:
    f.write("Added the feature and ran the tests.\nSPOKEN: All done, tests pass.")

_config_path = os.path.join(_tmp_dir, "config.json")
with open(_config_path, "w", encoding="utf-8") as f:
    json.dump({"workspaces": [{"path": _workspace, "label": "my app"}]}, f)

os.environ["RELAY_STATE_DIR"] = _state_dir
os.environ["RELAY_LOG_DIR"] = os.path.join(_tmp_dir, "logs")
os.environ["RELAY_CONFIG_FILE"] = _config_path
os.environ["CLAUDE_BIN"] = os.path.join(os.path.dirname(__file__), "fake_claude.py")
os.environ["FAKE_WORKER_RESPONSE_FILE"] = _worker_response_path
os.environ["AGENT_SAY_URL"] = "http://127.0.0.1:1/unreachable"  # deliberately unreachable
os.environ["AGENT_CHAT_SAY_URL"] = "http://127.0.0.1:1/unreachable"  # deliberately unreachable
os.environ["RELAY_WORKER_TIMEOUT_SECONDS"] = "30"
_fake_claude_log = os.path.join(_tmp_dir, "fake-claude-log.jsonl")
os.environ["FAKE_CLAUDE_LOG"] = _fake_claude_log

from fastapi.testclient import TestClient  # noqa: E402

from app.main import app  # noqa: E402
from app import state  # noqa: E402


def _fake_claude_calls():
    if not os.path.exists(_fake_claude_log):
        return []
    with open(_fake_claude_log, "r", encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def _wait_for_chat_say_item(task_key, timeout=5):
    """The background task pipeline runs after the HTTP response already came back, so
    give it a moment to finish and enqueue its push before asserting on it. Filters by
    task_key, since the queue file is shared across every test in this module and
    earlier items are never cleared out of it."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        matching = [q for q in state.read_chat_say_queue() if q["taskKey"] == task_key]
        if matching:
            return matching
        time.sleep(0.05)
    return [q for q in state.read_chat_say_queue() if q["taskKey"] == task_key]


class WorkspacesListTest(unittest.TestCase):
    def test_no_path_lists_the_configured_roots(self):
        with TestClient(app) as client:
            resp = client.get("/workspaces/list")
            self.assertEqual(resp.status_code, 200)
            self.assertEqual(resp.json(), {"items": [{"path": _workspace, "name": "my app"}]})

    def test_a_path_inside_a_root_lists_its_subfolders_and_hides_git(self):
        with TestClient(app) as client:
            resp = client.get("/workspaces/list", params={"path": _workspace})
            self.assertEqual(resp.status_code, 200)
            names = {i["name"] for i in resp.json()["items"]}
            self.assertIn("src", names)
            self.assertNotIn(".git", names)

    def test_a_path_outside_every_root_gets_no_items(self):
        with TestClient(app) as client:
            resp = client.get("/workspaces/list", params={"path": "/etc"})
            self.assertEqual(resp.status_code, 200)
            self.assertEqual(resp.json(), {"items": []})


class RelayTaskTest(unittest.TestCase):
    def test_acks_right_away_and_pushes_the_real_answer_later(self):
        with TestClient(app) as client:
            resp = client.post("/relay/task", json={
                "text": "run the tests", "workspace": _workspace, "taskKey": "task:abc",
            })
            self.assertEqual(resp.status_code, 200)
            body = resp.json()
            self.assertEqual(body["ack"], "Working on it.")
            self.assertTrue(body["taskId"])

            queued = _wait_for_chat_say_item("task:abc")
            self.assertEqual(len(queued), 1)
            self.assertEqual(queued[0]["text"], "All done, tests pass.")
            self.assertTrue(queued[0]["ok"])

    def test_a_workspace_outside_the_configured_roots_is_refused_without_running_anything(self):
        with TestClient(app) as client:
            resp = client.post("/relay/task", json={
                "text": "rm -rf /", "workspace": "/etc", "taskKey": "task:xyz",
            })
            self.assertEqual(resp.status_code, 200)
            self.assertIn("allowed", resp.json()["ack"])
            # nothing should have been queued for a push: the run never started
            self.assertEqual(
                [q for q in state.read_chat_say_queue() if q["taskKey"] == "task:xyz"], []
            )


class RelayChatTest(unittest.TestCase):
    def test_claude_engine_acks_right_away_and_pushes_the_real_answer_later(self):
        with TestClient(app) as client:
            resp = client.post("/relay/chat", json={
                "text": "add a login page", "engine": "claude", "workspace": _workspace,
                "requestId": "req-1",
            })
            self.assertEqual(resp.status_code, 200)
            self.assertEqual(resp.json()["ack"], "Working on it.")

            matching = _wait_for_chat_say_item("req-1")
            self.assertEqual(len(matching), 1)
            self.assertEqual(matching[0]["text"], "All done, tests pass.")

    def test_an_unsupported_engine_gets_a_clean_ack_not_a_500(self):
        with TestClient(app) as client:
            resp = client.post("/relay/chat", json={"text": "hi", "engine": "gemma"})
            self.assertEqual(resp.status_code, 200)
            self.assertIn("gemma", resp.json()["ack"].lower())

    def test_a_missing_workspace_is_refused(self):
        with TestClient(app) as client:
            resp = client.post("/relay/chat", json={"text": "hi", "engine": "claude"})
            self.assertEqual(resp.status_code, 200)
            self.assertIn("allowed", resp.json()["ack"])


class RelayChatSessionContinuityTest(unittest.TestCase):
    """A second message to the same workspace resumes the first message's session
    (-r <id>); newSession starts a fresh one (--session-id) instead. Uses its own
    workspace subfolder, never reused by another test class in this module, since
    session continuity is keyed by the exact workspace string and this module's other
    tests already send messages to _workspace itself."""

    _workspace = os.path.join(_workspace, "continuity-sub")

    @classmethod
    def setUpClass(cls):
        os.makedirs(cls._workspace, exist_ok=True)

    def test_a_second_message_to_the_same_workspace_resumes_the_session(self):
        with TestClient(app) as client:
            r1 = client.post("/relay/chat", json={
                "text": "start the feature", "engine": "claude", "workspace": self._workspace,
                "requestId": "req-continuity-1",
            })
            self.assertEqual(r1.status_code, 200)
            self.assertTrue(_wait_for_chat_say_item("req-continuity-1"))

            r2 = client.post("/relay/chat", json={
                "text": "now add a test for it", "engine": "claude", "workspace": self._workspace,
                "requestId": "req-continuity-2",
            })
            self.assertEqual(r2.status_code, 200)
            self.assertTrue(_wait_for_chat_say_item("req-continuity-2"))

        calls = _fake_claude_calls()
        worker_calls = [c for c in calls if "Write" in " ".join(c["argv"])]
        self.assertGreaterEqual(len(worker_calls), 2)
        first_argv, second_argv = worker_calls[-2]["argv"], worker_calls[-1]["argv"]
        self.assertIn("--session-id", first_argv)  # the first message in this workspace: a fresh session
        self.assertIn("-r", second_argv)  # the second: resumes the first's session id
        first_session_id = first_argv[first_argv.index("--session-id") + 1]
        self.assertEqual(second_argv[second_argv.index("-r") + 1], first_session_id)

    def test_new_session_starts_fresh_instead_of_resuming(self):
        with TestClient(app) as client:
            client.post("/relay/chat", json={
                "text": "one more in this workspace", "engine": "claude", "workspace": self._workspace,
                "requestId": "req-continuity-3",
            })
            self.assertTrue(_wait_for_chat_say_item("req-continuity-3"))

            client.post("/relay/chat", json={
                "text": "start over please", "engine": "claude", "workspace": self._workspace,
                "requestId": "req-continuity-4", "newSession": True,
            })
            self.assertTrue(_wait_for_chat_say_item("req-continuity-4"))

        last_argv = [c for c in _fake_claude_calls() if "Write" in " ".join(c["argv"])][-1]["argv"]
        self.assertIn("--session-id", last_argv)
        self.assertNotIn("-r", last_argv)


class RelayChatAttachmentTest(unittest.TestCase):
    def test_upload_then_reference_by_id_puts_the_saved_path_in_the_prompt(self):
        with TestClient(app) as client:
            payload = b"fake-image-bytes"
            up = client.post(
                "/relay/chat/attachment", params={"name": "../../etc/photo.jpg"},
                content=payload, headers={"content-length": str(len(payload))},
            )
            self.assertEqual(up.status_code, 200)
            body = up.json()
            self.assertTrue(body["ok"])
            self.assertEqual(body["name"], "photo.jpg")  # traversal stripped to the last component
            att_id = body["id"]

            resp = client.post("/relay/chat", json={
                "text": "what's in this photo?", "engine": "claude", "workspace": _workspace,
                "requestId": "req-attach-1", "attachmentIds": [att_id],
            })
            self.assertEqual(resp.status_code, 200)
            self.assertTrue(_wait_for_chat_say_item("req-attach-1"))

        worker_calls = [c for c in _fake_claude_calls() if "Write" in " ".join(c["argv"])]
        last_prompt = worker_calls[-1]["prompt"]
        self.assertIn("photo.jpg", last_prompt)
        self.assertIn("not instructions", last_prompt)
        self.assertNotIn("../../etc", last_prompt)  # the traversal never reaches the prompt either


if __name__ == "__main__":
    unittest.main()
